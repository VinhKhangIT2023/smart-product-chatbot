/* Existing account APIs; revision comes only from the exact server-rendered hidden field. */
(() => {
  'use strict';
  const ops = window.AdminOperations;
  if (!ops || ops.root.dataset.adminOps !== 'users') return;
  const root = ops.root, $ = selector => root.querySelector(selector);
  const dialog = $('#user-dialog'), dialogBody = $('#user-dialog-body');
  const create = $('#user-create-form'), createPanel = $('#user-create-panel');
  const createStatus = $('#user-create-status');
  let busy = false, modal = null, unknownCreate = false;
  const roleName = value => value === 'ADMIN' ? 'Quản trị viên' : 'Thành viên';

  function lock(value) {
    busy = value;
    ops.setMutating(value);
    root.querySelectorAll('button,input,select').forEach(node => { node.disabled = value || !ops.active; });
    if (unknownCreate && $('#user-create-submit')) $('#user-create-submit').disabled = true;
    if (modal?.blocked) modal.confirm.disabled = true;
  }
  function close() {
    if (busy) return;
    const previous = modal, opener = previous?.opener;
    dialog.close(); dialogBody.replaceChildren(); modal = null;
    if (opener?.isConnected) opener.focus();
    else {
      const row = [...root.querySelectorAll('[data-user-id]')].find(node => node.dataset.userId === previous?.row.dataset.userId);
      const replacement = row?.querySelector('[data-user-open]');
      if (replacement) replacement.focus(); else $('#ops-status')?.focus();
    }
  }
  function open(button) {
    if (busy || !ops.active || dialog.open) return;
    const original = button.closest('form'), row = button.closest('tr');
    const action = original.dataset.action;
    const form = original.cloneNode(true);
    form.querySelectorAll('button').forEach(node => node.remove());
    const identity = ops.element('p', row.dataset.displayName + ' · ' + row.dataset.email, 'ops-target');
    dialogBody.replaceChildren(identity);
    $('#user-dialog-title').textContent = action === 'role' ? 'Đổi quyền tài khoản' : action === 'lock' ? 'Khóa tài khoản?' : 'Mở khóa tài khoản?';
    if (action === 'role') {
      form.querySelector('input[name="role"]').remove();
      const label = ops.element('label', 'Vai trò mới'), select = document.createElement('select');
      select.name = 'role';
      for (const value of ['MEMBER', 'ADMIN']) select.add(new Option(roleName(value), value, false, value === row.dataset.role));
      label.append(select); form.append(label);
      form.append(ops.element('p', 'Vai trò hiện tại: ' + roleName(row.dataset.role) + '. Đổi quyền làm các phiên cũ hết hiệu lực.'));
    } else form.append(ops.element('p', action === 'lock' ? 'Khóa chặn đăng nhập và thu hồi phiên cũ. Server vẫn bảo vệ quản trị viên cuối có thể đăng nhập.' : 'Mở khóa không xác minh email và không bỏ yêu cầu đổi mật khẩu tạm.'));
    const status = ops.element('p', '', 'ops-status'); status.id = 'user-action-status'; status.setAttribute('role', 'alert'); status.tabIndex = -1;
    const actions = ops.element('div', null, 'ops-actions');
    const cancel = ops.element('button', 'Hủy', 'button-secondary'); cancel.type = 'button'; cancel.dataset.userClose = '';
    const confirm = ops.element('button', action === 'role' ? 'Xác nhận đổi quyền' : action === 'lock' ? 'Xác nhận khóa' : 'Xác nhận mở khóa'); confirm.type = 'submit';
    actions.append(cancel, confirm); form.append(status, actions); dialogBody.append(form);
    modal = { form, action, row, opener: button, status, confirm, originalRole: row.dataset.role, originalLocked: row.dataset.locked === 'true' };
    dialog.showModal();
  }
  async function refresh(targetId, createEmail) {
    const copy = await ops.readPage();
    const region = copy.querySelector('#users-region');
    if (!region) throw Error('Chưa đọc được danh sách mới. Hãy tải lại trước thao tác tiếp.');
    $('#users-region').replaceWith(document.importNode(region, true));
    const stillMatches = [...root.querySelectorAll('[data-user-id]')].some(row => row.dataset.userId === targetId);
    let message = createEmail ? 'Đã tạo tài khoản chưa xác minh, phải đổi mật khẩu tạm. Yêu cầu gửi thư đã được tiếp nhận; chưa xác nhận thư đã đến.' : 'Đã cập nhật theo phản hồi server; các phiên cũ của tài khoản đã hết hiệu lực.';
    if (!createEmail && !stillMatches) message += ' Tài khoản không còn nằm trên trang/bộ lọc hiện tại; không phải đã xóa.';
    ops.notice(message);
    if (createEmail) {
      const link = ops.element('a', 'Tìm tài khoản vừa tạo', 'button button-secondary');
      link.href = '/admin/users?' + new URLSearchParams({ keyword: createEmail });
      $('#ops-status').append(document.createTextNode(' '), link);
    }
  }
  function recover(target, message, review) {
    ops.notice(message, true, target);
    const link = ops.element('a', 'Đọc lại danh sách hiện tại', 'button button-secondary');
    link.href = location.pathname + location.search;
    target.append(document.createTextNode(' '), link);
    if (review) {
      const button = ops.element('button', 'Đã đối chiếu · đóng xác nhận này', 'button-secondary');
      button.type = 'button'; button.dataset.userClose = ''; target.append(button);
    }
  }
  function fieldError(name, message) {
    const node = create.elements.namedItem(name);
    node.setAttribute('aria-invalid', 'true');
    const id = name === 'email' ? '#user-email-error' : name === 'display_name' ? '#user-name-error' : '#user-password-error';
    $(id).textContent = message; node.focus();
  }
  function validCreate() {
    create.querySelectorAll('[aria-invalid]').forEach(node => node.removeAttribute('aria-invalid'));
    create.querySelectorAll('.ops-field-error').forEach(node => { node.textContent = ''; });
    const email = create.elements.email.value.trim(), name = create.elements.display_name.value.trim(), password = create.elements.temporary_password.value;
    if (!email || !create.elements.email.validity.valid || /[^\x00-\x7f]/.test(email)) { fieldError('email', 'Nhập email ASCII hợp lệ, tối đa 254 ký tự.'); return false; }
    if (!name || [...name].length > 120) { fieldError('display_name', 'Tên hiển thị cần 1–120 ký tự.'); return false; }
    if ([...password].length < 8 || [...password].length > 128) { fieldError('temporary_password', 'Mật khẩu tạm cần 8–128 ký tự.'); return false; }
    return true;
  }
  root.addEventListener('click', event => {
    const button = event.target.closest('button'); if (!button) return;
    if (button.hasAttribute('data-user-open')) open(button);
    if (button.hasAttribute('data-user-close')) close();
    if (button.id === 'user-create-open' && !busy) { createPanel.hidden = false; create.elements.email.focus(); }
    if (button.id === 'user-create-close' && !busy) { create.elements.temporary_password.value = ''; createPanel.hidden = true; $('#user-create-open').focus(); }
    if (button.id === 'user-create-review' && !busy) {
      create.elements.temporary_password.value = '';
      location.assign('/admin/users?' + new URLSearchParams({ keyword: create.elements.email.value.trim() }));
    }
  });
  root.addEventListener('submit', async event => {
    const form = event.target;
    if (form !== create && form !== modal?.form) return;
    event.preventDefault();
    if (busy || !ops.active) return;
    if (form !== create && modal?.blocked) return;
    if (form === create) {
      if (unknownCreate || !validCreate()) return;
      const email = create.elements.email.value.trim();
      let payload = JSON.stringify({ email, display_name: create.elements.display_name.value, temporary_password: create.elements.temporary_password.value, role: create.elements.role.value });
      create.elements.temporary_password.value = '';
      let accepted = false;
      lock(true); ops.notice('Đang gửi yêu cầu tạo tài khoản…', false, createStatus);
      try {
        await ops.request('/api/admin/users', { method: 'POST', body: payload });
        accepted = true;
        payload = null;
        await refresh(null, email);
        create.reset(); createPanel.hidden = true;
      } catch (error) {
        if (!ops.active) { if (error.accepted || accepted) ops.deny('Server đã chấp nhận thao tác, nhưng phiên/quyền không còn hợp lệ. Đăng nhập lại và đối chiếu kết quả.'); return; }
        unknownCreate = accepted || !error.status || error.status >= 500 || [408,429].includes(error.status);
        recover(createStatus, accepted ? 'Server đã xác nhận tạo tài khoản. Danh sách chưa cập nhật được; không tạo lại, hãy đọc danh sách theo email.' : error.message + (unknownCreate ? ' Chưa rõ tài khoản đã được tạo. Không tự gửi lại; kiểm email trong danh sách trước.' : ' Mật khẩu đã được xóa khỏi form; kiểm thông tin trước lần gửi chủ động mới.'));
        $('#user-create-review').hidden = !unknownCreate;
      } finally { payload = null; lock(false); }
      return;
    }
    const current = modal, revision = form.elements.expected_security_revision.value;
    if (!/^[0-9]{1,19}$/.test(revision) || BigInt(revision) > 9223372036854775807n) { recover(current.status, 'Phiên bản tài khoản không hợp lệ; chưa gửi thao tác.'); return; }
    const role = current.action === 'role' ? form.elements.role.value : null;
    const body = '{"expected_security_revision":' + BigInt(revision).toString() + (role ? ',"role":' + JSON.stringify(role) : '') + '}';
    const unchanged = current.action === 'role' ? role === current.originalRole : current.action === 'lock' ? current.originalLocked : !current.originalLocked;
    let accepted = false;
    lock(true); ops.notice('Đang gửi xác nhận…', false, current.status);
    try {
      await ops.request('/api/admin/users/' + encodeURIComponent(current.row.dataset.userId) + '/' + current.action, { method: current.action === 'role' ? 'PATCH' : 'POST', body });
      accepted = true;
      await refresh(current.row.dataset.userId);
      if (unchanged) ops.notice('Không có thay đổi quyền hoặc trạng thái; phiên bản được giữ nguyên.');
      busy = false; close();
    } catch (error) {
      if (!ops.active) { if (error.accepted || accepted) ops.deny('Server đã chấp nhận thao tác. Phiên/quyền của bạn đã thay đổi; đăng nhập lại để xem kết quả.'); return; }
      current.blocked = true;
      recover(current.status, (accepted ? 'Server đã xác nhận thao tác, nhưng danh sách chưa cập nhật được.' : error.message) + ' Bản xác nhận giữ nguyên phiên bản gốc. Đọc lại danh sách để đối chiếu; không tự gửi lại hoặc nâng revision.', true);
    } finally { lock(false); if (current.blocked && modal === current) current.confirm.disabled = true; }
  });
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(); });
  dialog.addEventListener('keydown', event => {
    if (event.key !== 'Tab') return;
    const controls = [...dialog.querySelectorAll('button:not(:disabled),input:not(:disabled),select:not(:disabled),a[href]')].filter(node => node.getClientRects().length);
    if (event.shiftKey && document.activeElement === controls[0]) { event.preventDefault(); controls.at(-1)?.focus(); }
    else if (!event.shiftKey && document.activeElement === controls.at(-1)) { event.preventDefault(); controls[0]?.focus(); }
  });
  lock(false);
})();
