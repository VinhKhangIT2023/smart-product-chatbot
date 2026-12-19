(() => {
  'use strict';
  const U=window.PurchaseUI,app=document.getElementById('cart-app');let adding=false;
  if(app){
    const status=document.getElementById('cart-status'),list=document.getElementById('cart-items'),next=document.getElementById('cart-next');
    let view=null,busy=false,fresh=false,drafts={},timer;
    const note=value=>status.textContent=value;
    async function persist(){clearTimeout(timer);await U.save('cart',{drafts});document.getElementById('cart-draft-status').textContent=U.isDirty()?'Có bản nhập chưa được giữ.':'Bản nhập số lượng đã giữ tạm trong phiên web.';}
    U.setFlush(async()=>{if(busy)throw new U.ApiError('BUSY','Chờ thao tác giỏ đang xử lý trước khi chuyển trang.');await persist();});
    function controls(){
      document.querySelectorAll('[data-cart-action]').forEach(b=>b.disabled=busy||!fresh);document.querySelectorAll('[data-cart-quantity]').forEach(i=>i.disabled=busy);
      next.disabled=busy||!fresh||!view?.ready||Object.keys(drafts).length>0||app.dataset.mergePending==='true';
      document.getElementById('cart-block').textContent=app.dataset.mergePending==='true'?'Giỏ khách chưa gộp được. Bạn đang xem giỏ tài khoản; đăng xuất rồi đăng nhập lại để thử gộp.':Object.keys(drafts).length?'Có số lượng chưa cập nhật; hãy lưu hoặc bỏ bản nhập trước khi tiếp tục.':!fresh?'Cần tải giỏ thành công trước khi tiếp tục.':!view?.items.length?'Giỏ chưa có sản phẩm.':!view.ready?'Kiểm các dòng cảnh báo trước khi xác nhận toàn bộ giỏ.':'Giỏ chưa giữ hàng. Giá và hàng sẽ được kiểm lại khi xác nhận.';
    }
    function render(){
      list.replaceChildren();
      for(const line of view.items){
        const row=U.node('article','','cart-line'),image=U.node('a','','cart-image'),detail=U.node('div'),price=U.node('div','','cart-line-price');image.href='/products/'+encodeURIComponent(line.product_id);
        const src=line.card?.image_url||line.card?.images?.[0];
        image.append(U.node('span','Chưa có ảnh'));if(src){try{const url=new URL(src,location.origin);if(url.protocol==='https:'||url.origin===location.origin){const img=new Image();img.alt='';img.src=url.href;img.addEventListener('error',()=>img.remove());image.append(img);}}catch{}}
        const link=U.node('a',line.title||line.product_id);link.href=image.href;const heading=U.node('h2');heading.append(link);detail.append(heading,U.node('p','Mã: '+line.product_id,'muted'));
        for(const message of [line.issue,line.card?.warning].filter(Boolean))detail.append(U.node('p',message,'line-warning'));
        const quantity=U.node('div','','quantity-controls'),label=U.node('label','Số lượng'),input=U.node('input');input.type='text';input.inputMode='numeric';input.value=drafts[line.product_id]?.quantity??line.quantity;input.dataset.cartQuantity=line.product_id;input.setAttribute('aria-label','Số lượng '+(line.title||line.product_id));label.append(input);
        const update=value=>{input.value=value;drafts[line.product_id]??={quantity:value,base:line.quantity,version:view.cart_version};drafts[line.product_id].quantity=value;if(value===line.quantity)delete drafts[line.product_id];U.markDirty();controls();clearTimeout(timer);timer=setTimeout(()=>persist().catch(e=>note(e.message)),300);};input.addEventListener('input',()=>update(input.value));
        function button(title,action){const b=U.node('button',title,'button-secondary');b.type='button';b.dataset.cartAction='';b.addEventListener('click',action);return b;}
        const minus=button('−',()=>{if(U.validQuantity(input.value)&&BigInt(input.value)>1n)update(String(BigInt(input.value)-1n));}),plus=button('+',()=>{if(U.validQuantity(input.value)&&BigInt(input.value)<9223372036854775807n)update(String(BigInt(input.value)+1n));});minus.setAttribute('aria-label','Giảm số lượng');plus.setAttribute('aria-label','Tăng số lượng');
        quantity.append(minus,label,plus,button('Cập nhật',()=>mutate(line,'PATCH',input.value)),button('Bỏ bản nhập',()=>{delete drafts[line.product_id];U.markDirty();persist().then(render).catch(e=>note(e.message));}),button('Xóa',()=>{if(confirm('Xóa sản phẩm này khỏi giỏ?'))mutate(line,'DELETE');}));detail.append(quantity);
        if(drafts[line.product_id]&&drafts[line.product_id].version!==view.cart_version){detail.append(U.node('p','Giỏ đã đổi từ khi nhập. Bản nhập còn giữ; đối chiếu lượng hiện tại '+line.quantity+' trước khi dùng.','line-warning'),button('Dùng bản nhập với giỏ vừa tải',()=>{drafts[line.product_id].base=line.quantity;drafts[line.product_id].version=view.cart_version;persist().then(render).catch(e=>note(e.message));}));}
        const amount=line.card?.effective_price_vnd;price.append(U.node('strong',U.money(amount)),U.node('small','Đơn giá hiện tại'));if(amount&&/^[0-9]+$/.test(amount))price.append(U.node('p','Thành tiền đã lưu: '+U.money(String(BigInt(amount)*BigInt(line.quantity)))));
        row.append(image,detail,price);list.append(row);
      }
      if(!view.items.length)list.append(U.node('div','Giỏ của bạn chưa có sản phẩm. Hãy xem sản phẩm để lựa chọn.','empty-state'));
      const missing=Object.keys(drafts).filter(id=>!view.items.some(line=>line.product_id===id));if(missing.length){const n=U.node('div','Có bản nhập của dòng không còn trong giỏ. Kiểm lại trước khi bỏ bản nhập.','notice'),b=U.node('button','Bỏ bản nhập của dòng đã mất');b.type='button';b.addEventListener('click',()=>{missing.forEach(id=>delete drafts[id]);persist().then(render).catch(e=>note(e.message));});n.append(b);list.prepend(n);}
      document.getElementById('cart-total').textContent=U.money(view.total_vnd);document.getElementById('cart-count').textContent=view.items.length+' loại sản phẩm · '+view.items.reduce((sum,i)=>sum+BigInt(i.quantity),0n).toLocaleString('vi-VN')+' đơn vị · '+(view.owner_type==='GUEST'?'giỏ khách':'giỏ tài khoản');
      next.textContent=view.owner_type==='GUEST'?'Đăng nhập để tiếp tục':'Tiếp tục xác nhận';controls();
    }
    async function load(){fresh=false;controls();try{const result=await U.api('/api/cart');await U.verify();view=result;fresh=true;render();note('Đã tải giỏ. Chưa giữ hàng hoặc tạo đơn.');}catch(e){note(e.message+(view?' Dữ liệu đang hiển thị là lần tải trước.':''));controls();}}
    async function mutate(line,method,value){
      if(busy||!fresh)return;if(method==='PATCH'&&(!U.validQuantity(value)||(drafts[line.product_id]&&drafts[line.product_id].version!==view.cart_version))){note('Số lượng cần nguyên dương hợp lệ; đối chiếu bản nhập nếu giỏ đã đổi.');return;}
      busy=true;controls();try{await persist();await U.verify();await U.api('/api/cart/items/'+encodeURIComponent(line.product_id),method,JSON.stringify({...method==='PATCH'?{quantity:U.number(value)}:{},expected_cart_version:U.number(view.cart_version)}));await U.verify();delete drafts[line.product_id];await persist();await load();note('Đã cập nhật giỏ; chưa giữ hàng.');}
      catch(e){fresh=false;note(e.message+' Bản nhập được giữ; tải lại giỏ để đối chiếu trước thao tác mới.');}finally{busy=false;if(view)render();controls();}
    }
    document.getElementById('cart-reload').addEventListener('click',()=>{if(!busy)load();});next.addEventListener('click',async()=>{if(next.disabled)return;try{await persist();await U.verify();location.assign(view.owner_type==='GUEST'?'/auth/login?next=%2Fcart':'/checkout');}catch(e){note(e.message);}});
    addEventListener('purchase:cleared',e=>{view=null;drafts={};list.replaceChildren();document.getElementById('cart-total').textContent='';fresh=false;note(e.detail);controls();});
    U.init().then(entries=>{drafts=entries.cart?.drafts||{};return load();}).catch(e=>note(e.message));
  }
  // Save the exact add receipt before dispatch. A different product cannot replace an unknown request.
  document.addEventListener('click',async event=>{
    const button=event.target.closest('button[data-cart-product]');if(!button||button.disabled||adding)return;adding=true;button.disabled=true;button.dataset.cartBusy='true';
    let notice=button.nextElementSibling;if(!notice?.classList.contains('cart-add-status')){notice=U.node('p','','cart-add-status');notice.setAttribute('role','status');button.after(notice);}
    try{await U.api('/api/cart');await U.init();await U.verify();let attempt=U.entry('add');
      if(attempt&&!attempt.done&&attempt.product!==button.dataset.cartProduct)throw new U.ApiError('ADD_UNKNOWN','Có yêu cầu thêm sản phẩm khác chưa rõ kết quả. Quay lại sản phẩm đó để kiểm cùng mã thao tác.');
      if(!attempt||attempt.done)attempt={key:crypto.randomUUID(),product:button.dataset.cartProduct,done:false};button.dataset.operationKey=attempt.key;
      await U.save('add',attempt);await U.api('/api/cart/items','POST',{operation_key:attempt.key,product_id:attempt.product,quantity:1});await U.verify();attempt.done=true;await U.save('add',attempt);delete button.dataset.operationKey;notice.textContent='Đã thêm 1 đơn vị vào giỏ; chưa giữ hàng.';
    }catch(e){notice.textContent=e.message;}finally{adding=false;delete button.dataset.cartBusy;button.disabled=button.dataset.catalogAvailability!==undefined&&button.dataset.catalogAvailability!=='AVAILABLE';}
  });
})();
