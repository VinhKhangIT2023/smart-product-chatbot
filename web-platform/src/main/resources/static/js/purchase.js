(() => {
  'use strict';
  const csrf=document.querySelector('meta[name="purchase-csrf"]'),uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
  class ApiError extends Error {constructor(code,message,status=0){super(message);this.code=code;this.status=status;}}
  async function api(path,method='GET',body){
    let response,answer;
    try{response=await fetch(path,{method,credentials:'same-origin',cache:'no-store',signal:AbortSignal.timeout(12000),headers:body===undefined?{}:{'Content-Type':'application/json',[csrf.dataset.header]:csrf.content},...(body===undefined?{}:{body:typeof body==='string'?body:JSON.stringify(body)})});}
    catch{throw new ApiError('TRANSPORT_UNKNOWN','Chưa xác định kết quả. Không tự gửi lại; kiểm tra chủ động với yêu cầu đã giữ.');}
    try{answer=await response.json();}catch{throw new ApiError('TRANSPORT_UNKNOWN','Chưa đọc được kết quả. Giữ yêu cầu đã gửi để đối chiếu.');}
    if(!response.ok){const e=new ApiError(answer.error?.code||'UNAVAILABLE',answer.error?.message||'Chưa xử lý được yêu cầu.',response.status);if(['AUTHENTICATION_REQUIRED','SESSION_EXPIRED','PASSWORD_CHANGE_REQUIRED'].includes(e.code))dispatchEvent(new CustomEvent('purchase:invalidate',{detail:e.message}));throw e;}
    if(!answer.data||typeof answer.data!=='object')throw new ApiError('TRANSPORT_UNKNOWN','Chưa xác nhận dữ liệu trả về.');return answer.data;
  }
  function node(tag,text='',cls){const n=document.createElement(tag);n.textContent=text;if(cls)n.className=cls;return n;}
  const money=value=>value!==null&&/^[0-9]+$/.test(String(value))?BigInt(value).toLocaleString('vi-VN')+' VND':'Chưa có giá hợp lệ';
  const date=value=>value&&Number.isFinite(Date.parse(value))?new Date(value).toLocaleString('vi-VN',{timeZone:'Asia/Ho_Chi_Minh'}):'Không có hạn tỷ giá';
  function number(value){if(!/^[0-9]{1,19}$/.test(String(value))||BigInt(value)>9223372036854775807n)throw new ApiError('INVALID_INPUT','Số nguyên chưa hợp lệ.');return JSON.rawJSON(BigInt(value).toString());}
  const validQuantity=v=>/^[1-9][0-9]{0,18}$/.test(v)&&BigInt(v)<=9223372036854775807n;
  const paymentUrl=value=>{const u=new URL(value);if(u.protocol!=='https:'||u.hostname!=='sandbox.vnpayment.vn'||u.username||u.password)throw new ApiError('PAYMENT_URL_INVALID','Địa chỉ thanh toán chưa hợp lệ. Xem trạng thái đơn trước khi thử lại.');return u.href;};
  let expired=false,initializing=null,serial=0,state,tab,queue=Promise.resolve(),ready=false,dirty=false,saving=0,flush=async()=>{},epoch=0;
  function invalidate(message){epoch++;ready=false;dirty=false;state=null;dispatchEvent(new CustomEvent('purchase:cleared',{detail:message}));}
  addEventListener('purchase:invalidate',e=>{expired=true;invalidate(e.detail);});
  async function initialize(){
    try{tab=sessionStorage.getItem('thesis.purchase.tab');if(!uuid.test(tab||'')){tab=crypto.randomUUID();sessionStorage.setItem('thesis.purchase.tab',tab);}}
    catch{throw new ApiError('STORAGE_UNAVAILABLE','Cần cho phép mã tab tạm để giữ yêu cầu qua trang. Không lưu nhận hàng vào bộ nhớ trình duyệt.');}
    const version=epoch,fresh=await api('/api/purchase/ui-state?tab='+tab);if(version!==epoch)throw new ApiError('PURCHASE_UI_CHANGED','Phiên đã đổi.');state=fresh;ready=true;expired=false;return fresh.entries;
  }
  async function verify(){
    if(!ready)throw new ApiError('PURCHASE_UI_CHANGED','Phiên đã đổi. Tải lại trang để tiếp tục.');const scope=state.scope,version=epoch,fresh=await api('/api/purchase/ui-state?tab='+tab);
    if(version!==epoch||scope!==fresh.scope){invalidate('Tài khoản hoặc phiên đã đổi. Đã đóng thông tin cũ.');throw new ApiError('PURCHASE_UI_CHANGED','Phiên đã đổi.');}return true;
  }
  function save(slot,value){
    if(!ready)return Promise.reject(new ApiError('PURCHASE_UI_CHANGED','Chưa xác nhận được phiên mua hàng.'));
    const copy=structuredClone(value),version=epoch,stamp=++serial;dirty=true;saving++;
    const op=queue.then(async()=>{if(version!==epoch||!ready)throw new ApiError('PURCHASE_UI_CHANGED','Phiên đã đổi.');const answer=await api('/api/purchase/ui-state?tab='+tab,'PUT',{scope:state.scope,revision:state.revision,slot,value:copy});if(version!==epoch)throw new ApiError('PURCHASE_UI_CHANGED','Phiên đã đổi.');state=answer;if(stamp===serial)dirty=false;return answer;});
    queue=op.catch(()=>{});return op.catch(e=>{if(version===epoch)dirty=true;if(e.code==='PURCHASE_UI_CHANGED')invalidate(e.message);throw e;}).finally(()=>saving--);
  }
  function init(){if(ready)return Promise.resolve(state.entries);return initializing??=(initialize().finally(()=>initializing=null));}
  window.PurchaseUI={api,ApiError,node,money,date,number,validQuantity,paymentUrl,init,verify,save,entry:slot=>state?.entries[slot],canRecover:()=>expired,guard:async()=>{if(!ready&&!dirty)return;await flush();await queue;if(dirty)throw new ApiError('PURCHASE_UI_UNSAVED','Bản nhập chưa được giữ. Chưa chuyển trang.');},setFlush:fn=>flush=fn,isDirty:()=>dirty||saving>0,markDirty:()=>{serial++;dirty=true;}};
  document.addEventListener('click',async event=>{
    if(event.defaultPrevented||document.getElementById('chat-app'))return;const link=event.target.closest('a');if(!link||event.button||event.ctrlKey||event.metaKey||event.shiftKey||event.altKey||link.target==='_blank'||link.hasAttribute('download'))return;
    const url=new URL(link.href);if(url.origin!==location.origin||url.hash&&url.pathname===location.pathname)return;
    event.preventDefault();try{await window.PurchaseUI.guard();location.assign(url.href);}catch(e){const status=document.querySelector('[data-purchase-status]');if(status)status.textContent=e.message;}
  });
  document.addEventListener('submit',async event=>{const f=event.target;if(event.defaultPrevented||document.getElementById('chat-app')||f.method.toLowerCase()!=='get')return;event.preventDefault();try{await window.PurchaseUI.guard();HTMLFormElement.prototype.submit.call(f);}catch(e){document.querySelector('[data-purchase-status]').textContent=e.message;}});
  addEventListener('beforeunload',event=>{if(dirty||saving){event.preventDefault();event.returnValue='';}});
  addEventListener('pagehide',()=>{invalidate('Kiểm lại phiên khi quay lại trang.');document.querySelectorAll('[data-purchase-private]').forEach(n=>n.replaceChildren());document.querySelectorAll('[data-recipient]').forEach(n=>n.value='');});
  addEventListener('pageshow',e=>{if(e.persisted)location.reload();});
  document.addEventListener('visibilitychange',()=>{if(!document.hidden&&ready)verify().catch(e=>invalidate(e.message));});
})();
