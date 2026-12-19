(() => {
  'use strict';
  const privateHistory=document.querySelector('[data-private-history]');
  const menu=document.querySelector('.member-shell .role-sidebar details');
  if(menu){
    const narrow=matchMedia('(max-width:700px)');
    const layout=()=>{menu.open=!narrow.matches;};layout();narrow.addEventListener('change',layout);
  }
  // No credentials or private history survive a cached DOM. Reload rechecks current server ownership.
  addEventListener('pagehide',()=>{
    document.querySelectorAll('input[type=password]').forEach(input=>input.value='');
    if(privateHistory)privateHistory.replaceChildren();
  });
  addEventListener('pageshow',event=>{if(event.persisted)location.reload();});
})();
