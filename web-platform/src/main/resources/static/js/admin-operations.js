/* Shared lifetime and authorization fence for S06 admin views. No browser storage. */
(() => {
  'use strict';
  const root = document.querySelector('[data-admin-ops]');
  if (!root) return;
  const owner = root.dataset.adminOwner;
  const status = root.querySelector('#ops-status');
  const pending = new Set();
  let active = true, mutating = false;

  function element(tag, value, className) {
    const node = document.createElement(tag);
    if (value != null) node.textContent = String(value);
    if (className) node.className = className;
    return node;
  }
  function notice(message, failed = false, target = status) {
    if (!target) return;
    target.textContent = message;
    target.classList.toggle('ops-error', failed);
  }
  function wipe() {
    root.querySelectorAll('input,textarea').forEach(node => { node.value = ''; });
    root.querySelectorAll('[data-private]').forEach(node => node.replaceChildren());
    root.querySelectorAll('dialog').forEach(node => { if (node.open) node.close(); });
    root.querySelectorAll('button').forEach(node => { node.disabled = true; });
  }
  function deny(message = 'Phiên hoặc quyền quản trị đã thay đổi. Đăng nhập lại để tiếp tục.') {
    active = false;
    for (const controller of pending) controller.abort();
    wipe();
    document.querySelector('.ops-shell .role-sidebar nav')?.setAttribute('hidden', '');
    notice(message, true);
    const link = element('a', 'Đăng nhập lại', 'button button-secondary');
    link.href = '/auth/login';
    status?.append(document.createTextNode(' '), link);
  }
  async function transport(url, options = {}) {
    if (!active) throw Error('Trang quản trị đã đóng.');
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 12000);
    pending.add(controller);
    try {
      const response = await fetch(url, { credentials: 'same-origin', cache: 'no-store', redirect: 'error', ...options, signal: controller.signal });
      if (response.status === 401 || response.status === 403) {
        deny();
        throw Object.assign(Error('Phiên hoặc quyền quản trị đã hết hiệu lực.'), { status: response.status });
      }
      if (!active) throw Error('Trang quản trị đã đóng.');
      return response;
    } finally {
      clearTimeout(timer);
      pending.delete(controller);
    }
  }
  async function readPage(url = location.href) {
    const target = new URL(url, location.href);
    if (target.origin !== location.origin) throw Error('Đường dẫn quản trị chưa hợp lệ.');
    const response = await transport(target.href, { headers: { Accept: 'text/html' } });
    if (!response.ok) throw Object.assign(Error('Chưa đọc được trang quản trị hiện tại.'), { status: response.status });
    const documentCopy = new DOMParser().parseFromString(await response.text(), 'text/html');
    if (!active) throw Error('Trang quản trị đã đóng.');
    const view = documentCopy.querySelector('[data-admin-ops]');
    if (!owner || !view || view.dataset.adminOwner !== owner) {
      deny();
      throw Object.assign(Error('Tài khoản hoặc phiên bản bảo mật đã đổi.'), { status: 401 });
    }
    return documentCopy;
  }
  async function request(url, options = {}) {
    const headers = { Accept: 'application/json', ...options.headers };
    if (options.body !== undefined) {
      headers['Content-Type'] = 'application/json';
      headers['X-CSRF-TOKEN'] = document.querySelector('input[name="_csrf"]')?.value || '';
    }
    const response = await transport(url, { ...options, headers });
    let answer;
    try { answer = await response.json(); }
    catch { throw Object.assign(Error('Chưa đọc được kết quả server.'), { status: response.status }); }
    if (!response.ok) throw Object.assign(Error(answer.error?.message || 'Chưa xử lý được yêu cầu.'), { status: response.status, code: answer.error?.code });
    if (!answer || !Object.hasOwn(answer, 'data')) throw Error('Chưa xác nhận được dữ liệu trả về.');
    // Revalidate after the data response: an older request must not restore a previous owner's view.
    try { await readPage(); }
    catch (error) { error.accepted = options.body !== undefined; throw error; }
    return answer.data;
  }
  function decimal(value, suffix = '') {
    if (value == null) return 'Chưa có dữ liệu (N/A)';
    if (typeof value !== 'string') return 'Chưa có dữ liệu (N/A)';
    const match = /^(-?)([0-9]+)(?:\.([0-9]+))?$/.exec(String(value));
    if (!match) return 'Chưa có dữ liệu (N/A)';
    const integer = BigInt(match[2]).toLocaleString('vi-VN');
    return match[1] + integer + (match[3] ? ',' + match[3] : '') + suffix;
  }
  const menu = document.querySelector('.ops-shell .role-sidebar details');
  const narrow = matchMedia('(max-width:700px)');
  const collapse = () => { if (menu) menu.open = !narrow.matches; };
  collapse(); narrow.addEventListener('change', collapse);
  addEventListener('pagehide', () => { active = false; for (const controller of pending) controller.abort(); wipe(); });
  addEventListener('pageshow', event => { if (event.persisted) location.reload(); });
  addEventListener('beforeunload', event => { if (mutating) { event.preventDefault(); event.returnValue = ''; } });
  document.addEventListener('click', event => { if (mutating && event.target.closest('a[href]')) event.preventDefault(); }, true);
  window.AdminOperations = { root, element, notice, deny, request, readPage, decimal, setMutating: value => { mutating = value; }, get active() { return active; } };
})();
