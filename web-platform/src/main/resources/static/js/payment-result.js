(() => {
  'use strict';
  const card = document.getElementById('payment-result-card');
  if (!card) return;

  const panels = [...card.querySelectorAll('[data-payment-state]')];
  const reload = document.getElementById('payment-result-reload');
  const update = document.getElementById('payment-result-update');
  const login = document.getElementById('payment-result-login');
  const deadline = Date.now() + 120000;
  let timer;
  let busy = false;
  let closed = false;

  function schedule() {
    if (closed || card.dataset.state !== 'WAITING' || document.hidden) return;
    if (Date.now() >= deadline) {
      update.textContent = 'Vẫn đang chờ xác nhận. Bạn có thể tải lại trạng thái hoặc xem lại đơn sau.';
      return;
    }
    timer = setTimeout(refresh, 5000);
  }

  async function refresh() {
    if (busy || closed || document.hidden) return;
    if (card.dataset.state === 'WAITING' && Date.now() >= deadline) {
      schedule();
      return;
    }
    busy = true;
    try {
      const response = await fetch(card.dataset.statusUrl, {
        cache: 'no-store', credentials: 'same-origin', signal: AbortSignal.timeout(10000)
      });
      if (closed) return;
      if ([401, 403, 404].includes(response.status)) {
        closed = true;
        card.hidden = true;
        login.hidden = response.status !== 401;
        update.textContent = response.status === 401
          ? 'Phiên đăng nhập đã hết hạn. Đăng nhập lại để xem kết quả của đơn.'
          : 'Không thể xem kết quả của đơn bằng tài khoản hiện tại.';
        return;
      }
      if (!response.ok) throw new Error('Payment status unavailable');
      const {data} = await response.json();
      if (closed) return;
      if (!panels.some(panel => panel.dataset.paymentState === data?.state)) throw new Error('Unknown payment state');
      if (data.state !== card.dataset.state) {
        card.dataset.state = data.state;
        for (const panel of panels) panel.hidden = panel.dataset.paymentState !== data.state;
        reload.hidden = data.state !== 'WAITING';
      }
      update.textContent = '';
    } catch {
      if (!closed) update.textContent = 'Chưa cập nhật được trạng thái. Vui lòng thử tải lại trang.';
    } finally {
      busy = false;
      schedule();
    }
  }

  document.addEventListener('visibilitychange', () => {
    clearTimeout(timer);
    refresh();
  });
  addEventListener('pagehide', () => {
    closed = true;
    clearTimeout(timer);
    card.hidden = true;
  });
  addEventListener('pageshow', event => {
    if (event.persisted) location.reload();
  });
  schedule();
})();
