"use strict";
// VND values are integer strings. Never round a published amount through Number.
const catalogPriceText = value => value === null || value === '' ? 'Chưa có giá hợp lệ'
  : (/^[0-9]+$/.test(value) ? BigInt(value).toLocaleString('vi-VN') : value) + ' VND';
document.querySelectorAll('[data-catalog-price][data-price]').forEach(node => {
  node.textContent = catalogPriceText(node.dataset.price);
});
document.querySelectorAll(".product-image img").forEach((image) => {
  image.addEventListener("error", () => { image.hidden = true; });
  if (image.complete && image.naturalWidth === 0) image.hidden = true;
});

// Gallery changes presentation only; catalog, price and cart IDs stay authoritative.
document.querySelectorAll('[data-detail-image]').forEach(button => {
  button.addEventListener('click', () => {
    const image = document.getElementById('detail-main-image');
    if (!image) return;
    image.hidden = false; image.src = button.dataset.detailImage;
    document.querySelectorAll('[data-detail-image]').forEach(item => item.setAttribute('aria-pressed', String(item === button)));
  });
});
// Store only supported public list parameters, never private form or chat content.
try {
  if (document.body.dataset.catalogEndpoint === 'list') {
    const query = new URLSearchParams(), current = new URLSearchParams(location.search);
    for (const key of ['keyword','category_id','min_price_vnd','max_price_vnd','page','size']) if (current.has(key)) query.set(key, current.get(key));
    sessionStorage.setItem('thesis.catalog.return', '/products' + (query.size ? '?' + query : ''));
  }
  const saved = sessionStorage.getItem('thesis.catalog.return');
  if (saved && /^\/products(?:\?|$)/.test(saved)) {
    const url = new URL(saved, location.origin);
    if (url.origin === location.origin && url.pathname === '/products') document.querySelectorAll('[data-catalog-return]').forEach(link => link.href = url.href);
  }
} catch (_) { /* Ordinary list links remain usable without browser storage. */ }

// Read-only refresh. Server remains authoritative for every cart/checkout
// mutation; an in-flight or uncertain operation key is never discarded here.
(() => {
  const buttons = [...document.querySelectorAll('[data-catalog-availability]')];
  if (!buttons.length) return;
  async function refresh() {
    try {
      if (document.hidden) return;
      const endpoint = document.body.dataset.catalogEndpoint;
      const detail = !endpoint && !document.querySelector('.catalog-filters');
      const path = endpoint && endpoint !== 'list' ? endpoint : detail
        ? '/api/products/' + encodeURIComponent(buttons[0].dataset.cartProduct)
        : '/api/products' + window.location.search;
      const response = await fetch(path, {credentials: 'same-origin', cache: 'no-store', headers: {Accept: 'application/json'}});
      if (!response.ok) return;
      const payload = await response.json();
      const products = detail ? [payload.data] : payload.data.items;
      const byId = new Map(products.map(product => [product.product_id, product]));
      for (const button of buttons) {
        const product = byId.get(button.dataset.cartProduct);
        if (button.dataset.cartBusy || button.dataset.operationKey) continue;
        const container = button.closest('article');
        if (!product) {
          button.dataset.catalogAvailability = 'UNAVAILABLE'; button.disabled = true;
          button.textContent = 'Tạm chưa thể thêm vào giỏ';
          container.querySelector('[data-catalog-warning]').textContent = 'Danh mục đã thay đổi. Tìm lại sản phẩm để xem thông tin mới.';
          continue;
        }
        const price = container.querySelector('[data-catalog-price]');
        if (price.hasAttribute('data-price')) {
          price.dataset.price = product.effective_price_vnd ?? '';
          price.textContent = catalogPriceText(product.effective_price_vnd);
        } else price.textContent = product.effective_price_vnd === null ? 'Chưa có giá hợp lệ' : product.effective_price_vnd + ' VND';
        const stock = container.querySelector('[data-catalog-stock]');
        if (stock) stock.textContent = product.availability === 'OUT_OF_STOCK' ? 'Hết hàng' : product.availability === 'UNAVAILABLE' ? 'Chưa thể mua sản phẩm này.' : '';
        container.querySelector('[data-catalog-warning]').textContent = product.warning || '';
        button.dataset.catalogAvailability = product.availability;
        button.disabled = product.availability !== 'AVAILABLE';
        button.title = product.warning || '';
        button.textContent = button.disabled ? 'Tạm chưa thể thêm vào giỏ' : 'Thêm 1 vào giỏ';
      }
    } catch (_) { /* Keep the last rendered view; never enable from a failed read. */ }
    finally { window.setTimeout(refresh, 30000); }
  }
  window.setTimeout(refresh, 1000);
})();
