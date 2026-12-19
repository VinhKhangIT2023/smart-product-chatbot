(() => {
  'use strict';
  const app=document.getElementById('checkout-app');if(!app)return;const U=window.PurchaseUI,$=id=>document.getElementById(id);
  let data={recipient:{name:'',phone:'',address:''},quote:null,attempt:null,created:null},busy=false,ready=false,paymentReady=false,timer;
  const say=text=>$('checkout-status').textContent=text;
  function recipient(){return {name:$('recipient-name').value,phone:$('recipient-phone').value,address:$('recipient-address').value};}
  async function persist(){clearTimeout(timer);data.recipient=recipient();await U.save('checkout',data);$('checkout-draft-status').textContent=U.isDirty()?'Có thông tin chưa được giữ.':'Đã giữ tạm trong phiên web này. Thông tin nhận hàng không chuyển sang AI.';}
  U.setFlush(async()=>{if(busy&&!data.attempt)throw new U.ApiError('BUSY','Chờ thao tác xác nhận đang xử lý.');await persist();});
  function controls(){
    $('checkout-preview').disabled=busy||!ready||!!data.attempt||!!data.created;
    $('checkout-confirm').disabled=busy||!ready||!!data.created||(!data.attempt&&(!data.quote||!paymentReady));
    $('checkout-confirm').textContent=data.attempt?'Kiểm lại yêu cầu đã gửi':'Xác nhận tạo đơn demo';
    $('checkout-new').hidden=!data.created;$('checkout-new').disabled=busy||!ready;
    for(const el of document.querySelectorAll('[data-recipient]'))el.readOnly=busy||!!data.attempt||!!data.created;
    $('checkout-check-payment').disabled=busy||!ready;
    $('checkout-payment').hidden=!data.created;
  }
  function render(){
    const lines=$('checkout-lines');lines.replaceChildren();
    if(data.quote){for(const line of data.quote.items){const row=U.node('article','','checkout-line');const link=U.node('a',line.title);link.href='/products/'+encodeURIComponent(line.product_id);row.append(link,U.node('p',line.quantity+' × '+U.money(line.unit_price_vnd)),U.node('strong',U.money(line.line_total_vnd)));lines.append(row);}
      $('checkout-total').textContent=U.money(data.quote.total_vnd);$('checkout-price-context').textContent=data.quote.valid_until?'Giá quy đổi có hiệu lực tới '+U.date(data.quote.valid_until)+'. Giá và hàng được kiểm lại khi tạo đơn.':'Giá VND ấn định. Bản xem trước chưa giữ hàng; giá và hàng được kiểm lại khi tạo đơn.';
    }else{$('checkout-total').textContent='Chưa có bản xem trước';$('checkout-price-context').textContent='Bấm Xem trước đơn để kiểm toàn bộ giỏ và giá hiện tại.';}
    $('checkout-order').replaceChildren();if(data.created){const order=data.created,link=U.node('a','Xem chi tiết đơn và trạng thái','button button-secondary');link.href='/account/orders/'+encodeURIComponent(order.order_id);$('checkout-order').append(U.node('h2','Đơn đã được ghi nhận'),U.node('p','Mã đơn: '+order.order_id),U.node('strong',U.money(order.amount_vnd)),U.node('p','Hạn giữ hàng: '+U.date(order.expires_at)),link);}
    controls();
  }
  async function readiness(){
    try{await U.verify();const answer=await U.api('/api/payments/readiness');await U.verify();paymentReady=answer.ready===true;}catch{paymentReady=false;}
    $('checkout-payment-status').textContent=paymentReady?'Thanh toán sandbox sẵn sàng.':'Thanh toán tạm chưa sẵn sàng. Bạn có thể xem trước giỏ; chưa thể tạo đơn mới.';controls();
  }
  async function preview(){
    if(busy||!ready||data.attempt||data.created)return;busy=true;data.quote=null;render();
    try{await persist();await U.verify();const cart=await U.api('/api/cart');await U.verify();if(!cart.ready)throw new U.ApiError('CART_NOT_READY','Giỏ có dòng cần sửa hoặc chưa có giá hợp lệ. Quay lại giỏ để kiểm.');
      data.quote=await U.api('/api/checkouts/preview','POST',{cart_version:U.number(cart.cart_version)});await U.verify();await persist();say('Đã kiểm toàn bộ giỏ và giá. Hãy xem tổng trước khi xác nhận; chưa tạo đơn hoặc giữ hàng.');
    }catch(e){data.quote=null;say(e.message);}finally{busy=false;render();}
  }
  function validate(){
    let first=null;const values=recipient();for(const [key,max] of [['name',120],['phone',32],['address',1000]]){const el=$('recipient-'+key),value=values[key];let error=!value.trim()?'Vui lòng nhập thông tin.':[...value].length>max?'Tối đa '+max+' ký tự.':/[\u0000-\u001f\u007f-\u009f]/.test(value)?'Thông tin không được chứa ký tự điều khiển hoặc xuống dòng.':key==='phone'&&(!/^[0-9+(). -]+$/.test(value)||!/[0-9]/.test(value))?'Điện thoại gồm chữ số, +, (), dấu chấm, gạch nối hoặc khoảng trắng.':'';el.setAttribute('aria-invalid',String(!!error));$('recipient-'+key+'-error').textContent=error;if(error&&!first)first=el;}first?.focus();return !first;
  }
  const refused=['INVALID_CHECKOUT_INPUT','CART_CHANGED','PRICE_CHANGED','STOCK_SHORTAGE','PRODUCT_UNAVAILABLE','PRICE_UNAVAILABLE','CART_EMPTY','CART_VERSION_LIMIT','CATALOG_UNAVAILABLE','PAYMENT_NOT_CONFIGURED'];
  $('checkout-form').addEventListener('submit',async event=>{
    event.preventDefault();if(busy||!ready||data.created||(!data.attempt&&(!data.quote||!paymentReady||!validate())))return;busy=true;controls();let dispatched=false;
    try{await U.verify();if(!data.attempt)data.attempt=JSON.stringify({quote_id:data.quote.quote_id,cart_version:U.number(data.quote.cart_version),recipient_name:$('recipient-name').value,recipient_phone:$('recipient-phone').value,recipient_address:$('recipient-address').value,checkout_key:crypto.randomUUID()});
      await persist();dispatched=true;const order=await U.api('/api/checkouts','POST',data.attempt);await U.verify();data.created=order;data.attempt=null;data.quote=null;await persist();say('Đơn đã được ghi nhận. Xem trạng thái lưu tại hệ thống; chưa xác nhận đã thanh toán từ thao tác tạo đơn.');
    }catch(e){
      if(dispatched&&refused.includes(e.code)){data.attempt=null;data.quote=null;await persist().catch(()=>{});say(e.message+' Giữ thông tin nhận hàng; lấy bản xem trước mới để kiểm và tự xác nhận lại.');}
      else say(e.message+(data.attempt?' Yêu cầu đã giữ nguyên; không lấy quote hoặc mã mới. Bấm kiểm lại chủ động hoặc xem Đơn của tôi.':''));
    }finally{busy=false;render();}
  });
  $('checkout-preview').addEventListener('click',preview);$('checkout-check-payment').addEventListener('click',readiness);
  $('checkout-new').addEventListener('click',async()=>{if(busy||!ready||!data.created)return;if(!confirm('Bắt đầu xem trước một đơn khác? Đơn đã tạo vẫn nằm trong Đơn của tôi.'))return;data={recipient:recipient(),quote:null,attempt:null,created:null};try{await persist();render();say('Chưa có bản xác nhận mới. Bấm xem trước để kiểm giỏ hiện tại.');}catch(e){say(e.message);}});
  $('checkout-payment').addEventListener('click',async()=>{if(busy||!data.created)return;busy=true;controls();try{await U.verify();const result=await U.api('/api/orders/'+encodeURIComponent(data.created.order_id));await U.verify();if(!result.payment_url)throw new U.ApiError('NO_PAYMENT_URL','Đơn vẫn được giữ. Chưa thể mở thanh toán; xem chi tiết để kiểm, chưa thanh toán lại nếu đã nhập OTP.');location.assign(U.paymentUrl(result.payment_url));}catch(e){say(e.message);}finally{busy=false;controls();}});
  for(const el of document.querySelectorAll('[data-recipient]'))el.addEventListener('input',()=>{U.markDirty();$('checkout-draft-status').textContent='Có thông tin chưa được giữ.';clearTimeout(timer);timer=setTimeout(()=>persist().catch(e=>say(e.message)),300);});
  addEventListener('purchase:cleared',e=>{ready=false;data={recipient:{name:'',phone:'',address:''},quote:null,attempt:null,created:null};for(const el of document.querySelectorAll('[data-recipient]'))el.value='';render();say(e.detail+' Đăng nhập lại và đối chiếu Đơn của tôi trước khi tạo yêu cầu khác.');});
  U.init().then(async entries=>{if(entries.checkout)data=entries.checkout;for(const key of ['name','phone','address'])$('recipient-'+key).value=data.recipient[key];ready=true;
    if(data.attempt)say('Có yêu cầu tạo đơn chưa rõ kết quả. Giữ nguyên mã và nội dung; chỉ kiểm lại chủ động, không tự gửi.');
    else if(data.created)say('Đang xem đơn đã ghi nhận trong phiên. Không tạo đơn lần nữa khi tải lại trang.');
    else if(data.quote){try{const cart=await U.api('/api/cart');await U.verify();if(cart.cart_version!==data.quote.cart_version||cart.generation_id!==data.quote.generation_id||!cart.ready||data.quote.valid_until&&Date.parse(data.quote.valid_until)<Date.now())data.quote=null;say('Đã kiểm giỏ hiện tại; giá và hàng vẫn được kiểm lại khi tạo đơn.');await persist();}catch(e){data.quote=null;say(e.message);}}
    render();await readiness();
  }).catch(e=>say(e.message));
})();
