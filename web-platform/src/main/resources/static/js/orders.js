/* Admin exceptions are read-only. Customer orders use customer-orders.js (S04). */
(() => {
  'use strict';
  const ops=window.AdminOperations;if(!ops||ops.root.dataset.adminOps!=='exceptions')return;
  const $=selector=>ops.root.querySelector(selector),content=$('#orders-content'),status=$('#orders-status');
  const reload=$('#orders-reload'),previous=$('#orders-previous'),next=$('#orders-next');
  let page=0,size=20,total=0n,busy=false,loaded=false;
  const parameter=new URLSearchParams(location.search).get('page');
  const initial=parameter!=null&&/^[0-9]{1,10}$/.test(parameter)&&BigInt(parameter)<=2147483647n?Number(parameter):0;
  const labels={QUEUED:'Đang chờ đối chiếu',RUNNING:'Đang đối chiếu',DONE:'Job đối chiếu đã kết thúc',NOT_QUEUED:'Chưa xếp job đối chiếu'};
  function controls(){reload.disabled=busy||!ops.active;previous.disabled=busy||!ops.active||page===0;next.disabled=busy||!ops.active||!loaded||BigInt(page+1)*BigInt(size)>=total;}
  function timestamp(value){
    if(typeof value!=='string'||!value.endsWith('Z'))return 'Chưa có thời điểm hợp lệ';const parsed=new Date(value);
    return Number.isFinite(parsed.getTime())?new Intl.DateTimeFormat('vi-VN',{timeZone:'Asia/Ho_Chi_Minh',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false}).format(parsed)+' (UTC+7)':'Chưa có thời điểm hợp lệ';
  }
  function render(data){
    if(!Array.isArray(data.items)||!Number.isInteger(data.page)||!Number.isInteger(data.size)||!/^[0-9]+$/.test(data.total))throw Error('Chưa xác nhận được trang ngoại lệ.');
    const fragment=document.createDocumentFragment();
    if(!data.items.length){const empty=ops.element('section',null,'ops-panel ops-empty');empty.append(ops.element('h2',data.page===0?'Chưa có ngoại lệ được ghi nhận':'Trang này chưa có ngoại lệ'),ops.element('p',data.page===0?'Không suy rằng mọi đơn đã được thanh toán hoặc đã giao.':'Dùng Trang trước hoặc quay về trang đầu để kiểm lại.'));const first=ops.element('a','Về trang đầu','button button-secondary');first.href='/admin/payment-exceptions';if(data.page>0)empty.append(first);fragment.append(empty);return fragment;}
    const wrap=ops.element('div',null,'ops-panel ops-table-wrap');wrap.tabIndex=0;wrap.setAttribute('role','region');wrap.setAttribute('aria-label','Bảng ngoại lệ, có thể cuộn ngang');
    const table=ops.element('table',null,'ops-table exception-table');table.append(ops.element('caption','Ngoại lệ thanh toán sandbox','sr-only'));
    const head=document.createElement('thead'),headRow=document.createElement('tr');for(const title of ['Đơn và mã thanh toán','Số tiền sandbox','Lý do','Đối chiếu','Cập nhật'])headRow.append(ops.element('th',title));head.append(headRow);table.append(head);const body=document.createElement('tbody');
    for(const item of data.items){const row=document.createElement('tr'),identity=document.createElement('td');identity.append(ops.element('strong',item.order_id),ops.element('small','Mã thanh toán: '+item.reference));row.append(identity,ops.element('td',ops.decimal(item.amount_vnd,' VND'),'ops-numeric'),ops.element('td',item.reason));const state=document.createElement('td');state.append(ops.element('span',labels[item.reconciliation_state]||'Trạng thái đối chiếu: '+item.reconciliation_state,'ops-badge'));if(item.reconciliation_state==='DONE')state.append(ops.element('small','Chưa có nghĩa ngoại lệ đã giải quyết.'));row.append(state,ops.element('td',timestamp(item.updated_at)));body.append(row);}
    table.append(body);wrap.append(table);fragment.append(wrap);return fragment;
  }
  async function load(requested){
    if(busy||!ops.active)return;busy=true;controls();ops.notice('Đang đọc danh sách ngoại lệ…',false,status);
    try{const data=await ops.request('/api/admin/payment-exceptions?'+new URLSearchParams({page:requested,size:20}));if(!ops.active)return;const result=render(data);page=data.page;size=data.size;total=BigInt(data.total);loaded=true;content.replaceChildren(result);$('#orders-total').textContent='Tổng '+total.toLocaleString('vi-VN')+' · trang '+(page+1);history.replaceState(null,'',location.pathname+(page?'?page='+page:''));ops.notice(data.items.length?'Đã đọc danh sách đang lưu. Không gọi cổng thanh toán.':'Đã đọc trang ngoại lệ; trạng thái rỗng khác lỗi tải.',false,status);}
    catch(error){if(!ops.active)return;ops.notice(error.message+(loaded?' Danh sách phía dưới vẫn là trang '+(page+1)+' đã tải trước đó; chưa cập nhật sang trang mới.':' Chưa đọc được danh sách, không coi là không có ngoại lệ.'),true,status);}
    finally{busy=false;controls();}
  }
  reload.addEventListener('click',()=>load(loaded?page:initial));previous.addEventListener('click',()=>{if(page>0)load(page-1);});next.addEventListener('click',()=>load(page+1));load(initial);
})();
