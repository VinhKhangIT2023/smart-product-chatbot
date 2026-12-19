/* Aggregate snapshots only: UTC cohorts, decimal strings, N/A, no polling. */
(() => {
  'use strict';
  const ops = window.AdminOperations;
  if (!ops || ops.root.dataset.adminOps !== 'statistics') return;
  const $ = selector => ops.root.querySelector(selector);
  const form = $('#statistics-filter'), from = $('#statistics-from'), to = $('#statistics-to');
  const content = $('#statistics-content'), status = $('#statistics-status'), button = $('#statistics-submit');
  const today = new Date(), start = new Date(today); start.setUTCDate(start.getUTCDate() - 29);
  const query = new URLSearchParams(location.search);
  from.value = query.get('from') || start.toISOString().slice(0, 10);
  to.value = query.get('to') || today.toISOString().slice(0, 10);
  let generation = 0;
  const labels = { PROCESSING: 'Đang xử lý', COMPLETED: 'Đã hoàn tất', REJECTED: 'Bị từ chối', UNKNOWN: 'Chưa xác định', PENDING: 'Chờ thanh toán', SUCCEEDED: 'Đã xác nhận thanh toán', FAILED: 'Thất bại', CANCELLED: 'Đã hủy', EXPIRED: 'Hết hạn' };
  function date(value) {
    if (!/^[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(value) || value.slice(0,4) < '1000' || value.slice(0,4) > '9998') return null;
    const parsed = new Date(value + 'T00:00:00Z');
    return Number.isFinite(parsed.getTime()) && parsed.toISOString().slice(0,10) === value ? parsed : null;
  }
  function rows(title, items, description) {
    const section = ops.element('section', null, 'ops-panel ops-metric-section');
    section.append(ops.element('h2', title));
    if (description) section.append(ops.element('p', description, 'ops-note'));
    const table = ops.element('table', null, 'ops-metric-table');table.append(ops.element('caption', title, 'sr-only'));
    const tbody = document.createElement('tbody');
    for (const [label,value,suffix = ''] of items) {
      const tr = document.createElement('tr'), th = ops.element('th', label); th.scope = 'row';
      tr.append(th, ops.element('td', ops.decimal(value, suffix))); tbody.append(tr);
    }
    table.append(tbody); section.append(table); return section;
  }
  function latency(title, value) {
    return rows(title, [['Số mẫu có đo',value.sample_count],['Lượt chưa đo được',value.missing_count],['Trung bình',value.mean_ms,' ms'],['Trung vị',value.median_ms,' ms'],['P95 · nearest-rank',value.p95_ms,' ms']], 'Chỉ HTTP AI và giải mã; N/A khác độ trễ thực 0 ms.');
  }
  function snapshot(data) {
    if (!data || data.timezone !== 'UTC' || !date(data.from) || !date(data.to) || !data.chat || !data.feedback || !data.timing || !data.trace_coverage || !data.orders) throw Error('Chưa xác nhận được cấu trúc số liệu UTC.');
    const fragment = document.createDocumentFragment();
    fragment.append(ops.element('h2', 'Số liệu từ ' + data.from + ' đến ' + data.to + ' · UTC', 'ops-snapshot-range'));
    const cards = ops.element('div', null, 'ops-kpis');
    for (const [label,value,suffix,scope] of [
      ['Cuộc tư vấn mới',data.chat.conversations_created,'','Theo ngày tạo cuộc'],
      ['Lượt nhận',data.chat.turns_received,'','Theo ngày nhận lượt'],
      ['Đơn tạo',data.orders.orders_created,'','Theo ngày tạo đơn'],
      ['Sandbox đã xác nhận',data.orders.confirmed.amount_vnd,' VND','Theo ngày xác nhận, gồm ngoại lệ']
    ]) { const card = ops.element('article', null, 'ops-panel ops-kpi'); card.append(ops.element('h3',label),ops.element('strong',ops.decimal(value,suffix)),ops.element('small',scope)); cards.append(card); }
    fragment.append(cards);
    const groups = ops.element('div', null, 'ops-metric-grid');
    groups.append(rows('Tư vấn', [
      ...Object.entries(data.chat.states).map(([key,value]) => [labels[key] || key,value]),
      ['Lượt có gợi ý',data.chat.turns_with_recommendations],['Vị trí sản phẩm trả về',data.chat.recommendations_returned],['Thẻ hợp lệ',data.chat.valid_cards],['Lượt lỗi hoặc chưa xác định',data.chat.error_turns]
    ], 'Lượt lỗi có thể chồng với trạng thái COMPLETED; không cộng như một trạng thái độc lập. Vị trí trả về không phải số sản phẩm duy nhất.'));
    const feedback = rows('Phản hồi hiện tại', [['Tổng phản hồi nhận được',data.feedback.total],['Phù hợp',data.feedback.suitable],['Tỷ lệ phù hợp / phản hồi nhận được',data.feedback.suitable_ratio]], 'Cohort theo ngày nhận lượt; dùng lựa chọn hiện tại. Đây không phải độ chính xác AI.');
    feedback.dataset.feedbackTotal = data.feedback.total; feedback.dataset.feedbackSuitable = data.feedback.suitable;
    groups.append(feedback,latency('Timing · lượt COMPLETED',data.timing.completed),latency('Timing · lượt UNKNOWN / REJECTED / FAILED',data.timing.failed));
    groups.append(rows('Đơn tạo trong khoảng ngày', Object.entries(data.orders.current_states).map(([key,value]) => [labels[key] || key,value]), 'Trạng thái đang lưu hiện tại, không phải ảnh chụp trạng thái cuối kỳ. Đọc thống kê không expire đơn hoặc nhả kho.'));
    groups.append(rows('Thanh toán sandbox trong khoảng ngày', [
      ['Tổng xác nhận · số đơn',data.orders.confirmed.count],['Tổng xác nhận',data.orders.confirmed.amount_vnd,' VND'],
      ['READY · số đơn',data.orders.ready.count],['READY',data.orders.ready.amount_vnd,' VND'],
      ['PAYMENT_EXCEPTION · số đơn',data.orders.exceptions.count],['PAYMENT_EXCEPTION',data.orders.exceptions.amount_vnd,' VND']
    ], 'Tổng xác nhận = READY + PAYMENT_EXCEPTION. Có thể gồm thanh toán của đơn tạo trước kỳ. READY chưa phải đã giao.'));
    fragment.append(groups);
    const metadata = ops.element('details', null, 'ops-panel ops-definitions');metadata.append(ops.element('summary','Mức đầy đủ metadata nghiên cứu'));
    metadata.append(rows('Metadata', [['Chưa biết chế độ AI',data.trace_coverage.mode_unknown],['Chưa có tham chiếu cấu hình',data.trace_coverage.config_missing],['Chưa gắn ca nghiên cứu',data.trace_coverage.test_case_missing],['Chưa có ràng buộc cứng riêng',data.trace_coverage.hard_constraints_missing]], 'Thiếu metadata không tự chứng minh lỗi mua hàng hoặc chất lượng AI; không backfill từ suy đoán.'));
    fragment.append(metadata);return fragment;
  }
  async function load() {
    const token = ++generation;
    content.replaceChildren(); $('#statistics-range-error').textContent = '';from.removeAttribute('aria-invalid');to.removeAttribute('aria-invalid');
    const first = date(from.value), last = date(to.value);
    if (!first || !last || last < first || (last - first) / 86400000 >= 366) {
      $('#statistics-range-error').textContent = 'Cần hai ngày UTC hợp lệ, từ trước hoặc bằng đến, tối đa 366 ngày.';
      const field = !first ? from : to;field.setAttribute('aria-invalid','true');field.focus();
      ops.notice('Khoảng ngày chưa hợp lệ; chưa gọi API thống kê.',true,status);button.disabled = false;return;
    }
    const params = new URLSearchParams({ from: from.value, to: to.value });history.replaceState(null,'',location.pathname + '?' + params);
    button.disabled = true;content.setAttribute('aria-busy','true');ops.notice('Đang tải thống kê…',false,status);
    try {
      const data = await ops.request('/api/admin/statistics?' + params);
      if (!ops.active || token !== generation) return;
      const result = snapshot(data);content.replaceChildren(result);
      ops.notice('Đã tải snapshot UTC đang lưu. Giá trị 0 và Chưa có dữ liệu (N/A) được phân biệt.',false,status);
    } catch (error) {
      if (!ops.active || token !== generation) return;
      content.replaceChildren();ops.notice(error.message + ' Chưa có kết quả cho khoảng ngày đang yêu cầu.',true,status);
    } finally {if (token === generation && ops.active) {button.disabled = false;content.removeAttribute('aria-busy');}}
  }
  form.addEventListener('submit', event => {event.preventDefault();load();});load();
})();
