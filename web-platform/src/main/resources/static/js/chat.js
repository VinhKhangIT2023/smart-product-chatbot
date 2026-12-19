(() => {
  'use strict';
  const app = document.getElementById('chat-app');
  if (!app) return;
  const byId = id => document.getElementById(id);
  const message = byId('chat-message'), status = byId('chat-status'), turns = byId('chat-turns');
  const start = byId('chat-start'), restart = byId('chat-restart'), send = byId('chat-send');
  const check = byId('chat-check'), more = byId('chat-more'), csrf = byId('chat-csrf');
  const available = app.dataset.available === 'true';
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
  let conversation = null, pending = null, timer = null, busy = false, lost = false, cursor = null, closed = false;
  const displayed = new Map(), insightViews = new Map();
  const full = app.dataset.full === 'true', launcher = byId('chat-launcher');
  const insights = app.querySelector('.chat-insights');
  let state = null, tab, ready = false, dirty = false, saving = 0, saveTimer, selected = null, epoch = 0, opener;
  let saveQueue = Promise.resolve(), selectedNeeds = null;
  turns.append(more);
  if (!full) turns.append(insights);
  try {
    tab = sessionStorage.getItem('thesis.chat.tab');
    if (!uuid.test(tab || '')) { tab = crypto.randomUUID(); sessionStorage.setItem('thesis.chat.tab', tab); }
  } catch (_) { notice('Trình duyệt đang chặn mã tab tạm. Cho phép sessionStorage để giữ tư vấn qua trang.'); return; }
  const statePath = '/api/chat/ui-state?tab=' + tab;
  function clearContent() {
    displayed.clear(); insightViews.clear(); selected = null; selectedNeeds = null;
    turns.querySelectorAll('.chat-turn,.chat-welcome').forEach(node => node.remove());
    app.classList.remove('has-chat-result');
    byId('chat-products').replaceChildren(); byId('chat-needs').replaceChildren();
    byId('chat-context-links').replaceChildren();
    byId('chat-loaded-count').textContent = '';
    const welcome = document.createElement('div'); welcome.className = 'chat-welcome';
    text(welcome, 'h3', 'Bạn đang cân nhắc món đồ nào?');
    text(welcome, 'p', available ? 'Chia sẻ loại sản phẩm, ngân sách và điều bạn quan tâm. Chỉ bấm gửi khi muốn tư vấn.' : 'Bạn có thể soạn bản nháp hoặc xem cuộc đã lưu có quyền truy cập. Chưa gửi yêu cầu mới khi dịch vụ chưa sẵn sàng.');
    turns.insertBefore(welcome, more);
    text(byId('chat-needs'), 'dt', 'Nhu cầu'); text(byId('chat-needs'), 'dd', 'Chưa có thông tin');
    text(byId('chat-products'), 'p', 'Chưa có kết quả được lưu.');
  }
  function invalidate(value) {
    epoch++; clearTimeout(timer); clearTimeout(saveTimer); ready = false;
    conversation = pending = null; dirty = false; message.value = ''; clearContent();
    byId('chat-draft-status').textContent = ''; byId('chat-reload-state').hidden = false;
    notice(value); controls();
  }
  async function sameOwner(scope) {
    const fresh = await api(statePath);
    if (fresh.scope === scope) return true;
    invalidate('Phiên hoặc tài khoản đã đổi. Đã đóng trạng thái cũ; tải lại để tiếp tục.'); return false;
  }
  function persist() {
    clearTimeout(saveTimer);
    if (!ready || !state) return Promise.reject(new ApiError('CHAT_UI_CHANGED', 'Chưa xác nhận được phiên tư vấn.'));
    if ([...message.value].length > 2000) return Promise.reject(new ApiError('INVALID_CHAT_UI', 'Bản nháp tối đa 2.000 ký tự; chưa được giữ qua trang.'));
    const payload = {conversation_id: conversation || '', draft: message.value, pending_id: pending?.id || '', active: true, clear: false};
    const scope = state.scope, version = epoch;
    saving++; byId('chat-draft-status').textContent = 'Đang giữ bản nháp tạm…';
    const operation = saveQueue.then(async () => {
      if (version !== epoch || !ready) throw new ApiError('CHAT_UI_CHANGED','Phiên đã đổi.');
      const result = await api(statePath, 'PUT', {...payload, scope, revision: state.revision});
      if (version !== epoch) return;
      state = result;
      if (conversation === (payload.conversation_id || null) && message.value === payload.draft && (pending?.id || '') === payload.pending_id) dirty = false;
      byId('chat-draft-status').textContent = dirty ? 'Có bản nháp chưa được giữ.' : 'Đã giữ tạm trong phiên web này.';
    });
    saveQueue = operation.catch(() => {});
    return operation.catch(error => {
      if (version === epoch) {
        if (['CHAT_UI_CHANGED','AUTHENTICATION_REQUIRED','SESSION_EXPIRED','PASSWORD_CHANGE_REQUIRED'].includes(error.code)) invalidate(error.message);
        else { ready = false; byId('chat-reload-state').hidden = false; notice(error.message + ' Chưa chuyển trang; tải lại trạng thái để kiểm tra.'); controls(); }
      }
      throw error;
    }).finally(() => saving--);
  }
  function selectTurn(id) {
    const value = insightViews.get(id); if (!value) return;
    if (selectedNeeds === value) return;
    selected = id;
    app.classList.add('has-chat-result');
    for (const [key, view] of insightViews) view.button.setAttribute('aria-pressed', String(key === id));
    byId('chat-needs-title').textContent = 'Nhu cầu ở lượt ' + value.number;
    byId('chat-products-title').textContent = 'Sản phẩm ở lượt ' + value.number;
    if (selectedNeeds && selectedNeeds !== value) selectedNeeds.needs.append(...byId('chat-needs').childNodes);
    byId('chat-needs').replaceChildren(...value.needs.childNodes);
    selectedNeeds = value;
    byId('chat-products').replaceChildren(value.grid);
  }
  async function initialize() {
    epoch++; const version = epoch; ready = false; controls();
    try {
      const fresh = await api(statePath); if (version !== epoch) return;
      state = fresh; ready = true; closed = lost = false; clearContent(); pending = null; cursor = null;
      const supplied = full ? new URL(location.href).searchParams.get('conversation_id') : null;
      conversation = supplied && uuid.test(supplied) ? supplied : fresh.active_conversation_id;
      const entry = fresh.entries[conversation || 'new']; message.value = entry?.draft || '';
      pending = entry?.pending_id ? {id: entry.pending_id} : null; dirty = false;
      byId('chat-reload-state').hidden = true;
      byId('chat-draft-status').textContent = entry ? 'Đã đọc bản nháp tạm trong phiên hiện tại.' : '';
      if (conversation && (full || !app.hidden)) { busy = true; await load(); busy = false; }
      else notice(available ? 'Chủ động bắt đầu tư vấn hoặc mở cuộc đã lưu.' : 'Tư vấn chưa sẵn sàng; bạn vẫn có thể giữ bản nháp tạm.');
      if (supplied && conversation && ready) await persist();
      if (pending && ready) schedule();
    } catch (error) {
      busy = false;
      if (['CHAT_NOT_FOUND','AUTHENTICATION_REQUIRED','SESSION_EXPIRED'].includes(error.code)) invalidate(error.message);
      else { ready = false; notice(error.message); byId('chat-reload-state').hidden = false; }
    } finally { controls(); }
  }
  async function openPanel() {
    opener = document.activeElement; app.hidden = false;
    if (launcher) { launcher.hidden = true; launcher.setAttribute('aria-expanded','true'); }
    if (ready && conversation && !displayed.size) {
      busy = true; controls();
      try { await load(); } catch (error) { notice(error.message); }
      finally { busy = false; controls(); }
    }
    message.focus({preventScroll:true});
  }
  function minimize() {
    app.hidden = true; launcher.hidden = false; launcher.setAttribute('aria-expanded','false');
    (opener?.isConnected ? opener : launcher).focus({preventScroll:true});
  }
  function notice(text) { status.textContent = text; }
  function controls() {
    start.disabled = !ready || closed || busy || !available || conversation !== null;
    restart.disabled = !ready || closed || busy || conversation === null;
    send.disabled = !ready || closed || busy || !available || !conversation || pending !== null || lost;
    message.disabled = !ready || busy || pending !== null;
    check.hidden = pending === null; check.disabled = !ready || busy;
    more.hidden = cursor === null; more.disabled = !ready || busy;
    byId('chat-count').textContent = [...message.value].length + '/2.000 ký tự';
  }
  class ApiError extends Error { constructor(code, text) { super(text); this.code = code; } }
  async function api(path, method = 'GET', input) {
    const headers = {Accept: 'application/json'};
    if (method !== 'GET') headers[csrf.dataset.header] = csrf.value;
    if (input !== undefined) headers['Content-Type'] = 'application/json';
    let response;
    try { response = await fetch(path, {method, headers, credentials: 'same-origin', cache: 'no-store', keepalive: method === 'PUT', body: input === undefined ? undefined : JSON.stringify(input)}); }
    catch (_) { throw new ApiError('TRANSPORT_UNKNOWN', 'Chưa nhận được kết quả. Kiểm tra lượt đã gửi hoặc bắt đầu lại; tin nhắn không được tự gửi lại.'); }
    let payload;
    try { payload = await response.json(); }
    catch (_) { throw new ApiError('TRANSPORT_UNKNOWN', 'Chưa đọc được kết quả; giữ tin nhắn và kiểm tra lại lượt đã gửi.'); }
    if (!response.ok) throw new ApiError(payload.error?.code || 'TRANSPORT_UNKNOWN', payload.error?.message || 'Chưa thể xử lý yêu cầu.');
    if (!payload.data) throw new ApiError('TRANSPORT_UNKNOWN', 'Chưa đọc được kết quả; vui lòng kiểm tra lượt đã gửi.');
    return payload.data;
  }
  function text(parent, tag, value, className) {
    const element = document.createElement(tag); element.textContent = value;
    if (className) element.className = className;
    parent.append(element); return element;
  }
  function retryable(turn) { return turn.status === 'FAILED' && turn.error_code === 'PROVIDER_RATE_LIMITED'; }
  function render(turn) {
    let article = displayed.get(turn.client_turn_id);
    if (!article) { article = document.createElement('article'); article.className = 'chat-turn'; displayed.set(turn.client_turn_id, article); turns.insertBefore(article, more); }
    turns.querySelector('.chat-welcome')?.remove();
    article.replaceChildren(); text(article, 'h3', 'Lượt ' + turn.turn_no);
    text(article, 'p', turn.message, 'chat-message');
    if (turn.status === 'PROCESSING') { text(article, 'p', 'Đang xử lý. Bạn có thể kiểm tra kết quả hoặc bắt đầu lại.'); return; }
    if (turn.status !== 'COMPLETED' || !turn.result) {
      if (retryable(turn)) { text(article, 'p', 'Dịch vụ AI đang giới hạn yêu cầu. Nhu cầu trước đó vẫn được giữ. Vui lòng chờ rồi chủ động gửi lại; hệ thống không tự gửi lại.'); return; }
      const failures = {REJECTED: 'Lượt tư vấn bị từ chối trước khi gọi AI. Bắt đầu cuộc mới để tiếp tục; tin nhắn không được tự gửi lại.',
        FAILED: 'Dịch vụ đã xử lý nhưng chưa tạo được kết quả tư vấn hợp lệ. Bắt đầu cuộc mới; tin nhắn không được tự gửi lại.',
        UNKNOWN: 'Chưa xác định kết quả lượt này. Bắt đầu lại trước khi gửi tin tiếp theo; tin nhắn không được tự gửi lại.'};
      text(article, 'p', failures[turn.status] || 'Chưa đọc được trạng thái lượt này. Kiểm tra lại kết quả trước khi tiếp tục.'); return;
    }
    const result = turn.result; text(article, 'p', result.reply, 'chat-reply');
    for (const warning of result.warnings) text(article, 'p', warning, 'chat-warning');
    const labels = {category: 'Loại vật dụng', size_space: 'Không gian sử dụng', price_range: 'Ngân sách', color: 'Màu sắc', material: 'Chất liệu', style: 'Phong cách', brand: 'Thương hiệu', free_text: 'Nhu cầu khác', product_size_text: 'Kích thước sản phẩm',
      retrieval_query: 'Mô tả tìm kiếm', item_role: 'Vai trò sản phẩm', named_size: 'Cỡ tiêu chuẩn', excluded_brands: 'Thương hiệu loại trừ', requirements: 'Yêu cầu cụ thể', parent_product: 'Thiết bị chính', compatible_with: 'Cần tương thích với'};
    const aspects = {product_type:'Loại hàng',brand:'Thương hiệu',material:'Chất liệu',color:'Màu',size:'Kích thước',compatibility:'Tương thích',bundle:'Thành phần bộ',theme:'Chủ đề',origin:'Xuất xứ',use_case:'Công dụng',feature:'Đặc tính'};
    function needValue(key, value) {
      if (value === null) return 'Chưa có thông tin';
      if (key === 'requirements' && Array.isArray(value)) return value.map(row => (row.required ? 'Bắt buộc' : 'Ưu tiên') + ' · ' + (aspects[row.aspect] || 'Yêu cầu') + ': ' + (row.polarity === 'exclude' ? 'không ' : '') + row.value).join('; ') || 'Chưa có yêu cầu';
      if (key === 'excluded_brands' && Array.isArray(value)) return value.join(', ') || 'Không có';
      if (key === 'item_role') return {primary:'Sản phẩm chính',accessory:'Phụ kiện',any:'Cả hai'}[value] || 'Chưa rõ';
      return typeof value === 'object' ? JSON.stringify(value) : String(value);
    }
    const needs = document.createElement('dl');
    for (const [key, value] of Object.entries(result.slots)) {
      if (!labels[key]) continue;
      text(needs, 'dt', labels[key] + (result.hard_constraints?.includes(key) ? ' · bắt buộc' : '')); text(needs, 'dd', needValue(key, value));
    }
    if (!needs.childElementCount) { text(needs, 'dt', 'Nhu cầu'); text(needs, 'dd', 'Chưa có thông tin'); }
    if (result.actual_count > 0) text(article, 'p', 'Có ' + result.valid_count + ' gợi ý có thể xem. Giá dưới đây là giá được lưu ở lượt tư vấn; khi mua cần kiểm giá hiện tại.');
    else if (result.action === 'SEARCH_PRODUCTS') text(article, 'p', 'Lượt này chưa có sản phẩm được trả về. Bạn có thể bổ sung nhu cầu hoặc chủ động bắt đầu cuộc tư vấn mới; hệ thống không tự gửi lại.');
    const actionMessages = {PRODUCT_DETAILS:'Thông tin chi tiết lấy từ catalog của mẫu đã chọn.', CATALOG_EXHAUSTED:'Chưa có mẫu khác trong phạm vi đã tìm. Bạn có thể đổi tiêu chí; điều này không có nghĩa toàn bộ cửa hàng hết hàng.',
      CLARIFY_PRODUCT:'Chọn mã hoặc số thứ tự mẫu cần xem.',CLARIFY_CATEGORY:'Mô tả rõ loại hàng bạn cần.',CLARIFY_COLOR:'Chọn màu cụ thể hoặc đổi yêu cầu màu.',CLARIFY_MATERIAL:'Làm rõ chất liệu hoặc đổi thành ưu tiên.',CLARIFY_NEED:'Bổ sung yêu cầu theo câu hỏi phía trên.'};
    if (actionMessages[result.action]) text(article, 'p', actionMessages[result.action]);
    const grid = document.createElement('div'); grid.className = 'chat-products-list'; grid.dataset.turn = turn.client_turn_id;
    if (!result.recommendations.length) text(grid, 'p', result.actual_count > 0 ? 'Không có thẻ sản phẩm hợp lệ để xem.' : 'Lượt này chưa có sản phẩm được trả về.');
    const choices = new Map(), sourceConversation = conversation, sourceEpoch = epoch;
    for (const recommendation of result.recommendations) {
      const card = recommendation.card, product = document.createElement('section'); product.className = 'chat-product';
      const imageBox = document.createElement('div'); imageBox.className = 'product-image'; text(imageBox, 'span', 'Ảnh sản phẩm');
      if (card.image_url && (/^https:\/\//i.test(card.image_url) || /^\/media\/[0-9a-f-]{36}$/.test(card.image_url))) {
        const image = document.createElement('img'); image.src = card.image_url; image.alt = card.title; image.loading = 'lazy'; image.referrerPolicy = 'no-referrer'; image.addEventListener('error', () => image.remove()); imageBox.append(image);
      }
      product.append(imageBox); const heading = document.createElement('h3'), link = document.createElement('a');
      link.href = '/products/' + encodeURIComponent(card.product_id); link.textContent = card.title; heading.append(link); product.append(heading);
      text(product, 'p', card.category_display_path ?? card.category_path, 'product-category'); text(product, 'p', /^[0-9]+$/.test(card.effective_price_vnd || '') ? BigInt(card.effective_price_vnd).toLocaleString('vi-VN') + ' VND' : 'Chưa có giá hợp lệ', 'product-price');
      const detail = text(product, 'a', 'Xem chi tiết →', 'button button-secondary'); detail.href = link.href;
      if (recommendation.match_type === 'near') text(product, 'p', recommendation.near_reason || 'Gợi ý gần với nhu cầu, có thể chưa đáp ứng đủ điều kiện.');
      if (card.availability !== 'AVAILABLE') text(product, 'p', 'Sản phẩm chưa thể mua ở thời điểm lượt tư vấn.');
      if (card.warning) text(product, 'p', card.warning);
      const add = text(product, 'button', 'Thêm 1 vào giỏ'); add.type = 'button'; add.dataset.cartProduct = card.product_id;
      add.disabled = card.availability !== 'AVAILABLE';
      if (add.disabled) add.textContent = 'Tạm chưa thể thêm vào giỏ';
      let group = choices.get(card.product_id);
      if (!group) { group = {choice: recommendation.suitable ?? null, saving: false, views: []}; choices.set(card.product_id, group); }
      const feedback = document.createElement('div'); feedback.className = 'feedback-controls'; feedback.setAttribute('role', 'group'); feedback.setAttribute('aria-label', 'Phản hồi gợi ý ở lượt ' + turn.turn_no);
      const yes = text(feedback, 'button', 'Phù hợp'), no = text(feedback, 'button', 'Không phù hợp'); yes.type = no.type = 'button';
      const saved = text(feedback, 'p', ''); saved.setAttribute('role', 'status');
      group.views.push({yes, no, saved});
      const update = error => {
        for (const view of group.views) {
          view.yes.disabled = view.no.disabled = group.saving;
          view.yes.setAttribute('aria-pressed', String(group.choice === true)); view.no.setAttribute('aria-pressed', String(group.choice === false));
          view.saved.textContent = error || (group.saving ? 'Đang lưu phản hồi…' : group.choice === null ? 'Chưa có phản hồi.' : 'Đã ghi nhận: ' + (group.choice ? 'phù hợp.' : 'không phù hợp.'));
        }
      };
      const choose = async suitable => {
        if (group.saving || !ready) return;
        group.saving = true; update();
        let failure = null;
        try {
          const result = await api('/api/chat/conversations/' + sourceConversation + '/turns/' + turn.client_turn_id + '/feedback/' + encodeURIComponent(card.product_id), 'PUT', {suitable});
          if (typeof result.suitable !== 'boolean') throw new ApiError('TRANSPORT_UNKNOWN', 'Chưa xác nhận phản hồi đã được lưu; vui lòng kiểm tra lại.');
          if (sourceEpoch !== epoch || !await sameOwner(state.scope)) return;
          group.choice = result.suitable;
        } catch (error) {
          if (['AUTHENTICATION_REQUIRED','SESSION_EXPIRED','ACCESS_DENIED','PASSWORD_CHANGE_REQUIRED'].includes(error.code)) invalidate(error.message);
          failure = error.message + ' Lựa chọn hiển thị trước đó được giữ; bạn có thể thử lưu lại.';
        }
        finally { group.saving = false; update(failure); }
      };
      yes.addEventListener('click', () => choose(true)); no.addEventListener('click', () => choose(false)); update(); product.append(feedback);
      grid.append(product);
    }
    if (result.recommendations.some(({card}) => card.pricing_mode === 'USD_DERIVED' && /^[0-9]+$/.test(card.effective_price_vnd || ''))) {
      const source = text(text(grid, 'p', '', 'snapshot-note'), 'a', 'Rates By Exchange Rate API');
      source.href = 'https://www.exchangerate-api.com';
      source.rel = 'noreferrer';
      source.lang = 'en';
    }
    const button = text(article, 'button', 'Xem nhu cầu & gợi ý lượt này', 'button-secondary'); button.type = 'button';
    button.addEventListener('click', () => selectTurn(turn.client_turn_id));
    insightViews.set(turn.client_turn_id, {needs, grid, button, number: turn.turn_no});
    if (!selected || selected === turn.client_turn_id) { selectedNeeds = null; selectTurn(turn.client_turn_id); }
    else button.setAttribute('aria-pressed', 'false');
  }
  function updateLoadedCount() {
    byId('chat-loaded-count').textContent = 'Đã tải ' + displayed.size + ' lượt. ' + (cursor === null ? 'Đã hiển thị hết các lượt đã lưu.' : 'Còn lượt mới hơn; chọn Xem các lượt tiếp theo.');
  }
  async function settle(turn) {
    render(turn);
    updateLoadedCount();
    if (turn.status === 'PROCESSING') { pending = {id: turn.client_turn_id}; notice('Đang xử lý; web chỉ kiểm tra kết quả, không gửi lại tin nhắn.'); schedule(); }
    else { pending = null; lost = lost || turn.status !== 'COMPLETED' && !retryable(turn); if (turn.status === 'COMPLETED') message.value = ''; notice(lost ? 'Bắt đầu lại để tiếp tục; nội dung đã lưu vẫn còn.' : retryable(turn) ? 'Dịch vụ AI đang giới hạn yêu cầu. Giữ nhu cầu và bản nháp; chờ dịch vụ sẵn sàng rồi chủ động gửi lại. Không cần bắt đầu cuộc mới.' : 'Đã nhận kết quả. Bạn có thể gửi nhu cầu tiếp theo.'); }
    dirty = true; await persist(); controls();
  }
  function schedule() { clearTimeout(timer); timer = setTimeout(poll, 2000); }
  async function poll() {
    if (!pending || !conversation || !ready) return;
    if (busy) { schedule(); return; }
    const current = conversation, id = pending.id, version = epoch;
    try { const turn = await api('/api/chat/conversations/' + current + '/turns/' + id); if (version === epoch && conversation === current && pending?.id === id && await sameOwner(state.scope)) await settle(turn); }
    catch (error) { if (version !== epoch || conversation !== current) return; if (['AUTHENTICATION_REQUIRED','SESSION_EXPIRED','ACCESS_DENIED','PASSWORD_CHANGE_REQUIRED'].includes(error.code)) { invalidate(error.message); return; } notice(error.message); if (['CHAT_NOT_FOUND'].includes(error.code)) { lost = true; clearTimeout(timer); } else schedule(); controls(); }
  }
  async function load(after = '0') {
    const current = conversation, version = epoch, scope = state.scope;
    let page;
    try { page = await api('/api/chat/conversations/' + current + '/turns?after_turn_no=' + after + '&limit=20'); }
    catch (error) {
      if (version === epoch && ['CHAT_NOT_FOUND','AUTHENTICATION_REQUIRED','SESSION_EXPIRED','ACCESS_DENIED','PASSWORD_CHANGE_REQUIRED'].includes(error.code)) invalidate(error.message);
      throw error;
    }
    if (version !== epoch || current !== conversation || !await sameOwner(scope)) return;
    lost = page.conversation_state !== 'ACTIVE'; cursor = page.next_after_turn_no;
    const related = byId('chat-context-links'); related.replaceChildren();
    for (const [id, label] of [[page.previous_conversation_id, 'Xem cuộc tư vấn trước'], [page.replacement_conversation_id, 'Xem cuộc tư vấn mới đã tạo']]) {
      if (id && uuid.test(id)) { const link = text(related, 'a', label); link.href = '/chat?conversation_id=' + id; }
    }
    for (const turn of page.items) { render(turn); if (turn.status === 'PROCESSING') { pending = {id: turn.client_turn_id}; schedule(); } }
    updateLoadedCount();
    if (app.dataset.historyPage && /^[0-9]{1,7}$/.test(app.dataset.historyPage)) {
      related.querySelectorAll('a').forEach(link => { const url = new URL(link.href); url.searchParams.set('history_page', app.dataset.historyPage); link.href = url.href; });
    }
    if (!selected && insightViews.size) selectTurn([...insightViews.keys()].at(-1));
    notice(lost ? 'Cuộc tư vấn này cần bắt đầu lại; nội dung đã lưu được giữ nguyên.' : 'Bạn đang xem cuộc tư vấn của mình.'); controls();
  }
  async function newConversation(replace) {
    if (!ready || busy || replace && !confirm('Bắt đầu cuộc mới? Lịch sử vẫn giữ; nhu cầu cũ không tự chuyển sang AI.')) return;
    busy = true; controls();
    try { await persist(); } catch (error) { busy = false; notice(error.message); controls(); return; }
    clearTimeout(timer);
    try {
      const created = await api(replace ? '/api/chat/conversations/' + conversation + '/restart' : '/api/chat/conversations', 'POST');
      if (!await sameOwner(state.scope)) return;
      conversation = created.conversation_id; pending = null; lost = false; cursor = null; clearContent(); byId('chat-context-links').replaceChildren();
      if (full) { const url = new URL(window.location.href); url.searchParams.set('conversation_id', conversation); window.history.replaceState(null, '', url); }
      dirty = true; await persist();
      notice('Cuộc tư vấn mới đã sẵn sàng.');
    } catch (error) {
      if (['CHAT_DEMO_LIMIT','CHAT_DEMO_EXPIRED','TRANSPORT_UNKNOWN'].includes(error.code)) closed = true;
      notice(error.code === 'TRANSPORT_UNKNOWN' ? 'Chưa xác định cuộc mới đã được tạo hay chưa. Không tạo lại tự động; xem lịch sử để đối chiếu.' : error.message);
    }
    finally { busy = false; controls(); if (pending) schedule(); }
  }
  byId('chat-form').addEventListener('submit', async event => {
    event.preventDefault(); if (send.disabled) return;
    const count = [...message.value.trim()].length;
    if (!count || count > 2000) { notice('Tin nhắn cần 1–2.000 ký tự.'); return; }
    const id = crypto.randomUUID(), version = epoch; let dispatched = false; pending = {id}; busy = true; controls();
    try { await persist(); dispatched = true; const result = await api('/api/chat/conversations/' + conversation + '/turns', 'POST', {client_turn_id: id, message: message.value}); if (version === epoch && await sameOwner(state.scope)) await settle(result); }
    catch (error) {
      if (version !== epoch) return;
      if (!dispatched) pending = null;
      const beforeClaim = ['INVALID_CHAT_INPUT','CHAT_REQUEST_TOO_LARGE','CHAT_CONTENT_TYPE_INVALID','INVALID_CHAT_QUERY','AI_UNAVAILABLE','CHAT_CAPACITY','CATALOG_UNAVAILABLE','CHAT_BUSY','CHAT_CONTEXT_LOST','CHAT_CONTEXT_CHANGED','CHAT_NOT_FOUND','AUTHENTICATION_REQUIRED','SESSION_EXPIRED','ACCESS_DENIED','PASSWORD_CHANGE_REQUIRED','CHAT_VERSION_EXHAUSTED'];
      if (beforeClaim.includes(error.code) || ['CHAT_DAILY_LIMIT','CHAT_RATE_LIMIT','CHAT_PROVIDER_NOT_READY'].includes(error.code)) pending = null;
      if (['CHAT_DEMO_LIMIT','CHAT_DEMO_EXPIRED'].includes(error.code)) { pending = null; closed = true; }
      if (['CHAT_CONTEXT_LOST','CHAT_CONTEXT_CHANGED','CHAT_NOT_FOUND','SESSION_EXPIRED'].includes(error.code)) lost = true;
      if (['AUTHENTICATION_REQUIRED','SESSION_EXPIRED','PASSWORD_CHANGE_REQUIRED'].includes(error.code)) invalidate(error.message);
      else { notice(error.message); if (ready) await persist().catch(() => {}); }
    } finally { busy = false; controls(); if (pending && ready) schedule(); }
  });
  start.addEventListener('click', () => newConversation(false)); restart.addEventListener('click', () => newConversation(true)); check.addEventListener('click', poll);
  more.addEventListener('click', async () => { busy = true; controls(); try { await load(cursor); } catch (error) { notice(error.message); } finally { busy = false; controls(); } });
  message.addEventListener('input', () => {
    dirty = true; byId('chat-count').textContent = [...message.value].length + '/2.000 ký tự';
    byId('chat-draft-status').textContent = 'Có bản nháp chưa được giữ.';
    clearTimeout(saveTimer); saveTimer = setTimeout(() => persist().catch(error => notice(error.message)), 300);
  });
  message.addEventListener('keydown', event => { if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) { event.preventDefault(); if (!send.disabled) byId('chat-form').requestSubmit(); } });
  launcher?.addEventListener('click', openPanel); byId('chat-minimize')?.addEventListener('click', minimize);
  byId('chat-expand')?.addEventListener('click', async () => { try { await window.PurchaseUI?.guard(); await persist(); location.assign('/chat' + (conversation ? '?conversation_id=' + conversation : '')); } catch (error) { notice(error.message); } });
  byId('chat-reload-state').addEventListener('click', () => { if (message.value && !confirm('Đọc lại bản nháp đã giữ? Nội dung chưa giữ có thể mất.')) return; initialize(); });
  document.addEventListener('keydown', event => { if (event.key === 'Escape' && !full && !app.hidden) { event.preventDefault(); minimize(); } });
  document.addEventListener('click', async event => {
    const link = event.target.closest('a');
    if (!link || event.defaultPrevented || event.button || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || link.target === '_blank' || link.hasAttribute('download')) return;
    const url = new URL(link.href); if (url.origin !== location.origin || url.hash && url.pathname === location.pathname && url.search === location.search) return;
    if (!full && (link.matches('[data-open-chat]') || url.pathname === '/chat' && !url.search)) { event.preventDefault(); openPanel(); return; }
    if (!ready || window.PurchaseUI?.canRecover()) { if (window.PurchaseUI) { event.preventDefault(); try { await window.PurchaseUI.guard(); location.assign(url.href); } catch (error) { notice(error.message); } } return; }
    event.preventDefault();
    if (busy && !pending) { notice('Chờ thao tác đang xử lý trước khi chuyển trang.'); return; }
    try { await window.PurchaseUI?.guard(); await persist(); location.assign(url.href); } catch (error) { notice(error.message); }
  });
  document.addEventListener('submit', async event => {
    const form = event.target;
    if (event.defaultPrevented || !(form instanceof HTMLFormElement) || form.method.toLowerCase() !== 'get') return;
    if (new URL(form.action).origin !== location.origin) return;
    event.preventDefault();
    if (busy && !pending) { notice('Chờ thao tác đang xử lý trước khi tìm sản phẩm.'); return; }
    try { await window.PurchaseUI?.guard(); if (ready) await persist(); HTMLFormElement.prototype.submit.call(form); } catch (error) { notice(error.message); }
  });
  addEventListener('beforeunload', event => { if (dirty || saving) { event.preventDefault(); event.returnValue = ''; } });
  addEventListener('pagehide', () => { epoch++; clearTimeout(timer); clearTimeout(saveTimer); message.value = ''; clearContent(); app.hidden = true; });
  addEventListener('pageshow', event => { if (event.persisted) { if (full) app.hidden = false; else { launcher.hidden = false; launcher.setAttribute('aria-expanded','false'); } initialize(); } });
  document.addEventListener('visibilitychange', () => { if (!document.hidden && ready) sameOwner(state.scope).catch(error => invalidate(error.message)); });
  // A lost account reported by checkout/cart also invalidates private assistant content immediately.
  addEventListener('purchase:invalidate', event => invalidate(event.detail));
  initialize();
})();
