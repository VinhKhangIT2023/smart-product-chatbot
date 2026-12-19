(() => {
  'use strict';
  const app=document.getElementById('orders-app');if(!app)return;const U=window.PurchaseUI,$=id=>document.getElementById(id),detail=app.dataset.mode==='detail',id=app.dataset.orderId;
  const paymentLabels={PENDING:'Chờ thanh toán',SUCCEEDED:'Đã thanh toán sandbox',FAILED:'Thanh toán thất bại',CANCELLED:'Đã hủy giữ hàng tại shop',EXPIRED:'Đã hết hạn giữ hàng'},fulfillmentLabels={WAITING_PAYMENT:'Đang chờ thanh toán',READY:'Sẵn sàng thực hiện đơn demo',NOT_STARTED:'Chưa thực hiện',PAYMENT_EXCEPTION:'Đã thanh toán nhưng chưa thể thực hiện'};
  const rawPage=new URL(location.href).searchParams.get('page')||'0',page=/^[0-9]{1,7}$/.test(rawPage)&&BigInt(rawPage)<=1000000n?Number(rawPage):0;
  let busy=false,ready=false,current=null,readd=null,pollTimer,pollUntil=Date.now()+600000;
  const say=text=>$('orders-status').textContent=text;
  function controls(){for(const b of document.querySelectorAll('.order-actions button'))b.disabled=busy||!ready;$('orders-reload').disabled=busy||!ready;}
  function hideActions(){if(!detail)return;for(const key of ['order-payment','order-cancel','order-readd'])$(key).hidden=true;}
  function badges(order,parent){const tags=U.node('div','','order-badges');tags.append(U.node('span',paymentLabels[order.payment_state]||order.payment_state,'state-label'),U.node('span',fulfillmentLabels[order.fulfillment_state]||order.fulfillment_state,'state-label'));parent.append(tags);}
  function renderDetail(result){
    const o=result.order;current=o;const content=$('orders-content');content.replaceChildren();
    const state=U.node('section','','purchase-card order-state');badges(o,state);state.append(U.node('h2',o.fulfillment_state==='PAYMENT_EXCEPTION'?fulfillmentLabels[o.fulfillment_state]:paymentLabels[o.payment_state]||o.payment_state),U.node('p','Mã đơn: '+o.order_id),U.node('p','Tạo lúc '+U.date(o.created_at)+' · giờ Việt Nam'));
    const message=o.fulfillment_state==='PAYMENT_EXCEPTION'?'Đã thanh toán nhưng chưa thể thực hiện. Shop cần kiểm tra ngoại lệ; không coi đơn này là thanh toán thất bại.':o.payment_state==='PENDING'?'Chưa nhận được xác nhận thanh toán. Nếu đã nhập OTP, vui lòng chờ đối chiếu và chưa thanh toán lại.':['EXPIRED','CANCELLED'].includes(o.payment_state)?'Đã nhả giữ hàng tại shop. Trạng thái này không xác nhận giao dịch VNPAY thất bại; nếu đã nhập OTP, chờ đối chiếu và chưa thanh toán lại.':'Đã tải trạng thái lưu tại hệ thống. Thanh toán chỉ dùng sandbox.';
    state.append(U.node('p',message));if(o.late_success)state.append(U.node('p','Hệ thống đã ghi nhận kết quả thanh toán đến muộn.','notice'));content.append(state);
    const columns=U.node('div','','purchase-columns'),items=U.node('section','','purchase-card'),summary=U.node('aside','','purchase-card purchase-summary');items.append(U.node('h2','Sản phẩm trong đơn'),U.node('p','Thông tin và giá đã lưu lúc xác nhận đơn.'));
    for(const line of o.items){const row=U.node('article','','checkout-line'),link=U.node('a',line.title);link.href='/products/'+encodeURIComponent(line.product_id);row.append(link,U.node('p',line.quantity+' × '+U.money(line.unit_price_vnd)),U.node('strong',U.money(line.line_total_vnd)));const attrs=Object.values(line.attributes||{}).filter(v=>typeof v==='string'&&v);if(attrs.length)row.append(U.node('p',attrs.join(' · '),'muted'));items.append(row);}
    summary.append(U.node('h2','Thanh toán và nhận hàng'),U.node('p','Tổng tiền đã khóa'),U.node('strong',U.money(o.amount_vnd),'purchase-total'),U.node('p','Hạn giữ hàng: '+U.date(o.expires_at)),U.node('p','Người nhận: '+o.recipient_name),U.node('p','Điện thoại: '+o.recipient_phone),U.node('p','Địa chỉ: '+o.recipient_address));columns.append(items,summary);content.append(columns);
    $('order-cancel').hidden=o.payment_state!=='PENDING';$('order-readd').hidden=!['FAILED','CANCELLED','EXPIRED'].includes(o.payment_state)||o.fulfillment_state==='PAYMENT_EXCEPTION'||readd?.done===true;
    if(o.payment_state==='PENDING'&&result.payment_url){U.paymentUrl(result.payment_url);$('order-payment').hidden=false;}
    $('orders-back').href='/account/orders?page='+page;say('Đã tải trạng thái lưu tại hệ thống. Thanh toán chỉ dùng sandbox.');
  }
  async function load(){
    if(busy||!ready)return;busy=true;controls();clearTimeout(pollTimer);hideActions();$('orders-content').replaceChildren();
    try{await U.verify();
      if(detail){const result=await U.api('/api/orders/'+encodeURIComponent(id));await U.verify();readd=U.entry('readd:'+id);renderDetail(result);if(['PENDING','EXPIRED','CANCELLED'].includes(current.payment_state)&&Date.now()<pollUntil)pollTimer=setTimeout(()=>{if(!document.hidden)load();},5000);}
      else{const result=await U.api('/api/orders?page='+page+'&size=20');await U.verify();
        for(const order of result.items){const card=U.node('article','','purchase-card order-list-card'),info=U.node('div'),link=U.node('a','Đơn '+order.order_id,'button button-secondary');link.href='/account/orders/'+encodeURIComponent(order.order_id)+'?page='+page;info.append(U.node('h2','Đơn hàng · '+U.date(order.created_at)));badges(order,info);info.append(U.node('p','Mã: '+order.order_id),U.node('p','Hạn giữ hàng: '+U.date(order.expires_at)));card.append(info,U.node('strong',U.money(order.amount_vnd),'order-amount'),link);$('orders-content').append(card);}
        if(!result.items.length)$('orders-content').append(U.node('div',page?'Trang này chưa có đơn. Quay về trang trước hoặc trang đầu.':'Bạn chưa có đơn hàng. Xem sản phẩm và giỏ để bắt đầu.','empty-state'));
        $('orders-total').textContent=result.total+' đơn · trang '+(page+1);$('orders-previous').hidden=page===0;$('orders-previous').href='/account/orders?page='+(page-1);$('orders-next').hidden=BigInt((page+1)*20)>=BigInt(result.total);$('orders-next').href='/account/orders?page='+(page+1);say('Đã tải danh sách đơn của tài khoản hiện tại.');}
    }catch(e){current=null;hideActions();$('orders-content').replaceChildren();say(e.message+' Chưa có dữ liệu vừa tải để xác nhận trạng thái.');if(!detail){$('orders-next').hidden=$('orders-previous').hidden=true;$('orders-total').textContent='';}}
    finally{busy=false;controls();}
  }
  $('orders-reload').addEventListener('click',()=>{pollUntil=Date.now()+600000;load();});
  if(detail){
    $('order-payment').addEventListener('click',async()=>{if(busy||!ready)return;busy=true;controls();try{await U.verify();const r=await U.api('/api/orders/'+encodeURIComponent(id));await U.verify();if(!r.payment_url||r.order.payment_state!=='PENDING')throw new U.ApiError('NO_PAYMENT_URL','Đơn đã đổi trạng thái hoặc chưa có URL. Tải lại và chưa thanh toán lại nếu đã nhập OTP.');location.assign(U.paymentUrl(r.payment_url));}catch(e){say(e.message);}finally{busy=false;controls();}});
    $('order-cancel').addEventListener('click',async()=>{if(busy||!ready||!confirm('Hủy giữ hàng tại shop? Thao tác này không xác nhận giao dịch VNPAY thất bại; nếu đã nhập OTP, nên chờ đối chiếu.'))return;busy=true;controls();let message;
      try{await U.verify();await U.api('/api/orders/'+encodeURIComponent(id)+'/cancel','POST',{});await U.verify();message='Đã hủy giữ hàng tại shop; giỏ không tự khôi phục. Kết quả thanh toán muộn vẫn có thể được đối chiếu.';}catch(e){message=e.message+' Tải lại để đối chiếu; không tự gửi lại hủy.';}finally{busy=false;await load();say(message);}});
    $('order-readd').addEventListener('click',async()=>{if(busy||!ready||readd?.done||!confirm('Thêm sản phẩm từ đơn vào giỏ hiện tại? Giá và lượng được kiểm theo giỏ, chưa tạo đơn hoặc giữ hàng.'))return;busy=true;controls();
      try{await U.verify();readd??={key:crypto.randomUUID(),done:false};await U.save('readd:'+id,readd);const result=await U.api('/api/orders/'+encodeURIComponent(id)+'/re-add-to-cart','POST',{operation_key:readd.key});await U.verify();readd.done=true;await U.save('readd:'+id,readd);$('order-readd').hidden=true;say('Đã thêm lại vào giỏ đúng một lần với mã thao tác này. Mở giỏ để xem giá và sửa lượng.'+(result.cart?.ready?'':' Có dòng cần kiểm; chưa thể mua toàn bộ giỏ.'));}
      catch(e){say(e.message+' Mã thao tác đã giữ trong phiên; kiểm lại chủ động cùng mã, không tự thêm lần nữa.');}finally{busy=false;controls();}});
  }
  addEventListener('purchase:cleared',e=>{ready=false;current=null;readd=null;clearTimeout(pollTimer);$('orders-content').replaceChildren();hideActions();say(e.detail);controls();});
  addEventListener('pagehide',()=>clearTimeout(pollTimer));document.addEventListener('visibilitychange',()=>{if(!document.hidden&&detail&&Date.now()<pollUntil)load();});
  U.init().then(()=>{ready=true;load();}).catch(e=>say(e.message));
})();
