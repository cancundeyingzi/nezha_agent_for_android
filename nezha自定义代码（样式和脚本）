<meta name="referrer" content="no-referrer">

<script>
  window.TrafficScriptConfig = {
    showTrafficStats: true,    // 显示流量统计
    insertAfter: true,         // 如果开启总流量卡片, 放置在总流量卡片后面
    interval: 60000,           // 60秒刷新缓存, 单位毫秒
    toggleInterval: 0,      // 4秒切换流量进度条右上角内容, 0秒不切换, 单位毫秒
    duration: 500,             // 缓进缓出切换时间, 单位毫秒
    enableLog: false           // 开启日志
  };
</script>
<script src="https://cdn.jsdelivr.net/gh/ziwiwiz/nezha-ui@main/traffic-progress.js"></script>
<script>
    //* 卡片显示上下行流量 */
    window.ShowNetTransfer = "true";
    //* 关掉人物插图 */
    window.DisableAnimatedMan = "true";
   //* 自定义描述 */
    window.CustomDesc = "ccdyz";
</script>
                                                            
<!-- 哪吒详情增强开始 · 适用于官方中文前台，复制整个标记区块即可。 -->
<!-- 网速窗格 · 右上角为当前周期的累计增量，悬停、聚焦或轻触查看合计及采样区间。 -->
<style>
.nz-speed-row{justify-content:space-between;gap:4px;position:relative;container-type:inline-size}
.nz-speed-row>section{min-width:0}
.nz-volume{display:grid;flex:none;justify-items:end;font-size:11px;font-weight:500;line-height:16px;font-variant-numeric:tabular-nums;white-space:nowrap;cursor:help;border:0;padding:0;background:none;color:inherit}
.nz-volume span:before{display:inline-block;margin-right:4px;font-weight:700;content:'↑';color:hsl(var(--chart-1))}
.nz-volume span+span:before{content:'↓';color:hsl(var(--chart-4))}
.nz-volume-info{position:absolute;right:0;top:calc(100% + 5px);z-index:45;max-width:100%;padding:10px 13px;border:1px solid hsl(var(--border));border-radius:10px;background:hsl(var(--card));color:hsl(var(--card-foreground));box-shadow:0 5px 20px #0002;white-space:pre-line;font-size:12px;line-height:1.7;font-variant-numeric:tabular-nums;pointer-events:none}
@container(max-width:270px){.nz-speed-row>section{gap:8px;flex:1}.nz-speed-row>section>div{width:auto;flex:1;white-space:nowrap}}
@container(max-width:240px){.nz-speed-row>section{gap:4px}.nz-speed-row>section p,.nz-volume{font-size:10px!important}}
</style>
<script>
(()=>{
  'use strict';
  if(window.__nzVolume) return;
  window.__nzVolume=true;
  const periods={'实时':60,'1 小时':3600,'1 天':86400,'7 天':604800,'30 天':2592000};
  const node=()=>location.pathname.match(/^\/server\/(\d+)\/?$/)?.[1];
  const recent=new Map();
  let active,frame=0,lastPoll=0;
  // 前台通常先连接 WebSocket，再加载自定义脚本。直接复用详情组件收到的服务器状态，
  // 不改写 WebSocket 构造器，不新建连接，也不从已四舍五入的 TiB 文本反推字节数。
  function sample(id,row){
    const name=document.querySelector('.server-info .server-name');
    for(const el of [name,row,document.querySelector('.server-info')]){
      if(!el)continue;
      const key=Object.keys(el).find(k=>k.startsWith('__reactFiber$'));
      for(let f=el[key];f;f=f.return){
        for(const props of [f.memoizedProps,f.alternate?.memoizedProps]){
          if(!props)continue;
          for(const s of [props,props.server,props.data,props.serverInfo,props.serverData,props.currentServer,props.item]){
            if(String(s?.id)!==id||!s?.state||!s.last_active)continue;
            const time=Date.parse(s.last_active);
            const point=[time,s.state.net_out_transfer,s.state.net_in_transfer];
            if(!point.every(v=>Number.isFinite(v)&&v>=0))continue;
            const list=recent.get(id)||[];
            if(time<=list.at(-1)?.[0])continue;
            list.push(point);
            while(list.length>1&&(list[1][0]<time-90000||list.length>180))list.shift();
            recent.set(id,list);
          }
        }
      }
    }
  }
  function bytes(n){
    const units=['B','KiB','MiB','GiB','TiB','PiB'];let i=0;
    while(n>=1024&&i<units.length-1){n/=1024;i++}
    return n.toFixed(i?2:0)+' '+units[i];
  }
  const stamp=t=>new Date(t).toLocaleString('zh-CN',{hour12:false});
  // 同一时间戳配对双向累计值。保留有效零值，不把缺测当作零流量。
  async function history(view){
    if(view.loading) return;
    view.loading=true;
    const task=view.task=new AbortController(),timeout=setTimeout(()=>task.abort(),16000);
    try{
      const [up,down]=await Promise.all(['out','in'].map(async dir=>{
        const m='net_'+dir+'_transfer';
        const res=await fetch('/api/v1/server/'+view.id+'/metrics?metric='+m+(view.period==='1d'?'':'&period='+view.period),{signal:task.signal,cache:'no-store'});
        const body=await res.json();
        if(!res.ok||!body.success||String(body.data?.server_id)!==view.id||body.data.metric!==m) throw Error();
        return new Map((body.data.data_points||[]).filter(p=>Number.isFinite(p.ts)&&Number.isFinite(p.value)&&p.value>=0).map(p=>[p.ts,p.value]));
      }));
      if(active!==view)return;
      view.fetched=Date.now();
      view.points=[...up].filter(([t])=>down.has(t)).map(([t,u])=>[t,u,down.get(t)]).sort((a,b)=>a[0]-b[0]);
      view.error=view.points.length?'':'暂无 TSDB 采样';
    }catch{view.error='历史读取失败，请检查权限或网络'}
    finally{clearTimeout(timeout);view.loading=false;view.next=Date.now()+60000;if(active===view)draw(view)}
  }
  // 时间窗以最新上报为终点。历史桶内的具体采样时刻不可见，跨桶边界只能估算。
  function calculate(view){
    const live=recent.get(view.id)||[],last=live.at(-1),span=view.seconds*1000;
    const now=Date.now(),step=view.step;
    const end=last?.[0]||Math.min(view.points.at(-1)?.[0]+step,view.fetched);
    const cutoff=(now-end>(last?30000:step+30000)?now:end)-span;
    if(!end||now-end>=span)return null;
    // 实时覆盖整个窗口后完全丢弃历史点。混合时删去可能与首个实时点重叠的聚合桶。
    const full=last&&live[0][0]<=cutoff;
    // TSDB 的时间戳是桶起点，累计值对应桶内末次采样。按桶末近似对齐，避免多扣一桶。
    const seq=full?live:view.points.filter(p=>!last||p[0]+step<=live[0][0])
      .map(([t,u,d])=>[Math.min(t+step,view.fetched),u,d]).concat(live);
    if(seq.length<2)return null;
    let i=seq.length-1;
    while(i>0&&seq[i][0]>cutoff)i--;
    if(i===seq.length-1)return null;
    const total=[0,0];let reset=false,gap=false,partial=seq[i][0]>cutoff;
    let start=seq[i][0];
    for(let j=i+1;j<seq.length;j++){
      const a=seq[j-1],z=seq[j],dt=z[0]-a[0];
      const maxGap=last&&a[0]>=live[0][0]?15000:step*2.5;
      const back=z[1]<a[1]||z[2]<a[2];
      if(dt>maxGap)gap=true;
      if(back)reset=true;
      // 大缺口或计数器回退不做跨界插值，回退区间仅累加新计数器值。
      if(a[0]<cutoff&&(dt>maxGap||back)){start=z[0];partial=true;continue}
      const fraction=Math.min(1,(z[0]-cutoff)/dt);
      if(a[0]<cutoff)start=cutoff;
      for(let k=1;k<=2;k++)total[k-1]+=(z[k]>=a[k]?z[k]-a[k]:z[k])*fraction;
    }
    if(start>=end)return null;
    const notes=[full?'实时上报':'历史采样'+(last?' + 实时上报':'')];
    if(partial)notes.push('窗口起点缺少约 '+Math.ceil((start-cutoff)/1000)+' 秒');
    if(gap)notes.push('采样有间断');if(reset)notes.push('计数器回退');
    if(now-end>(last?30000:step+30000))notes.push('数据已滞后');
    if(view.error&&!full)notes.push(view.error);
    return {total:total.map(Math.round),start,end,notes};
  }
  function draw(v){
    if(active!==v||!v.button.isConnected)return;
    // 历史请求未完成时不得把几秒的实时数据标为长周期流量。
    const live=recent.get(v.id);
    const ready=v.points.length>=2||(v.seconds===60&&live?.length>1&&live.at(-1)[0]-live[0][0]>=60000);
    const result=ready?calculate(v):null,title='最近 '+(v.seconds===60?'60 秒':v.label)+'流量';
    const lines=[title];let values=['—','—'];
    if(result){
      const {total:[up,down],start,end,notes}=result;
      values=[bytes(up),bytes(down)];
      lines.push('↑ 上传 '+values[0]+'　↓ 下载 '+values[1],'合计 '+bytes(up+down),stamp(start)+' 至 '+stamp(end),'估算 · '+notes.join(' · '));
    }else lines.push(v.error||(v.loading?'正在加载历史…':'等待有效采样'));
    v.button.querySelectorAll('span').forEach((s,i)=>{if(s.textContent!==values[i])s.textContent=values[i]});
    const text=lines.join('\n');
    if(v.tip.textContent!==text){v.tip.textContent=text;v.button.setAttribute('aria-label',lines.join('，'))}
  }
  // 跟随原生周期高亮以及增强版小时按钮。保留原图与中线，不改图表的高度。
  function mount(row,id,label){
    const seconds=periods[label],period=seconds<=86400?'1d':seconds/86400+'d';
    const button=document.createElement('button'),tip=document.createElement('div');
    button.type='button';button.className='nz-volume';button.innerHTML='<span>—</span><span>—</span>';
    tip.className='nz-volume-info';tip.hidden=true;tip.setAttribute('role','tooltip');
    row.classList.add('nz-speed-row');row.append(button,tip);
    button.onpointerenter=e=>{if(e.pointerType==='mouse')tip.hidden=false};
    button.onpointerleave=e=>{if(e.pointerType==='mouse')tip.hidden=true};
    button.onfocus=()=>{if(button.matches(':focus-visible'))tip.hidden=false};
    button.onclick=e=>{tip.hidden=e.pointerType==='touch'?!tip.hidden:false};
    button.onblur=()=>tip.hidden=true;
    button.onkeydown=e=>{if(e.key==='Escape')tip.hidden=true};
    active={id,label,seconds,period,step:{'1d':30000,'7d':1800000,'30d':7200000}[period],row,button,tip,points:[],next:0};
  }
  function sync(){
    frame=0;
    const id=node(),group=id&&document.querySelector('.server-info .nz-picker:not([data-testid])');
    const label=group?.querySelector('.nz-hour[aria-pressed=true]')?'1 小时':group?.querySelector('.rounded-full.px-3.text-foreground')?.textContent.trim();
    const row=periods[label]&&[...document.querySelectorAll('.server-charts > *')].find(c=>{
      const labels=[...c.querySelectorAll('p')].map(el=>el.textContent.trim());return labels.includes('上传')&&labels.includes('下载');
    })?.querySelector('section > div.flex.items-center');
    if(active&&(active.row!==row||active.id!==id||active.label!==label||!active.button.isConnected)){
      active.task?.abort();active.button.remove();active.tip.remove();active.row.classList.remove('nz-speed-row');active=null;
    }
    if(!row||document.hidden)return;
    // 限制高频图表动画触发的重复读取，路由变更时立即采样。
    if(!active||performance.now()-lastPoll>=400){sample(id,row);lastPoll=performance.now()}
    for(const [key,points] of recent)if(key!==id&&Date.now()-points.at(-1)[0]>120000)recent.delete(key);
    if(!active)mount(row,id,label);
    const live=recent.get(id),enough=label==='实时'&&live?.length>1&&live.at(-1)[0]-live[0][0]>=60000;
    if(!enough&&Date.now()>=active.next)history(active);
    const latest=live?.at(-1)?.[0];
    if(active.latest!==latest||!active.tip.textContent||Date.now()-active.drawn>=5000){
      active.latest=latest;active.drawn=Date.now();draw(active);
    }
  }
  function schedule(){if(!frame)frame=requestAnimationFrame(sync)}
  new MutationObserver(schedule).observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['class','aria-pressed']});
  document.addEventListener('visibilitychange',()=>{if(active)active.next=0;schedule()});
  setInterval(()=>{if(active&&!document.hidden)schedule()},1000);schedule();
})();
</script>
<!-- 在线页 · 长周期单独请求，避免将多年数据写入原生 1 天缓存。 -->
<style>
/* 当前主题的颜色变量保存 HSL 分量。原生指示器保留宽度、位置和过渡动画。 */
.nz-picker{max-width:100%;isolation:isolate}
.nz-picker>.active-indicator-fade-in{transition:transform .3s ease,width .3s ease!important;pointer-events:none}
.nz-picker.nz-picked>.active-indicator-fade-in{transform:translate(var(--nz-x),var(--nz-y))!important;width:var(--nz-w)!important;height:var(--nz-h)!important}
.nz-picker.nz-picked .text-foreground{color:hsl(var(--muted-foreground))!important}
.nz-picker .nz-option{position:relative;z-index:20;white-space:nowrap;border-radius:999px;cursor:pointer;font-size:12px;font-weight:500;line-height:16px;padding:6px 12px;color:hsl(var(--muted-foreground));transition:color .25s}
.nz-picker .nz-option:is([aria-pressed=true],:enabled:hover){color:hsl(var(--foreground))}
.nz-picker .nz-option:disabled{cursor:not-allowed;opacity:.4}
.nz-picker .nz-option[aria-busy=true]{cursor:progress;box-shadow:inset 0 -2px hsl(var(--foreground)/.35)}
.nz-year-view>:not(:first-child):not(.nz-months){display:none!important}
.nz-months{font-variant-numeric:tabular-nums;color:hsl(var(--foreground));min-width:0}
.nz-summary{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));padding:16px 0;margin-bottom:16px;row-gap:18px;text-align:center}
.nz-summary>div{display:grid;justify-items:center;gap:8px;align-content:start}
.nz-summary>div+div{border-left:1px solid hsl(var(--border)/.6)}
.nz-summary strong{font-size:clamp(16px,2vw,22px);font-weight:500;line-height:28px;letter-spacing:-.025em}
.nz-months small,.nz-months span{font-size:12px;line-height:16px;color:hsl(var(--muted-foreground))}
.nz-months small{font-size:11px}
.nz-months .nz-sheet{padding:16px 20px 20px}
.nz-sheet header,.nz-sheet article>div{display:flex;align-items:center;justify-content:space-between;gap:6px;flex-wrap:wrap}
.nz-sheet header{font-size:16px;font-weight:500}
.nz-sheet h4{font-size:13px;font-weight:600;margin:18px 0 8px}
.nz-grid{display:grid;grid-template-columns:repeat(6,minmax(0,1fr));gap:8px}
.nz-grid article{display:grid;gap:10px;border-radius:9px;padding:12px;background:hsl(var(--muted)/.55);font-size:12px}
.nz-grid b{font-weight:500}
.nz-meter{display:block;width:100%;height:5px;border-radius:8px;overflow:hidden;background:hsl(var(--foreground)/.09)}
.nz-meter i{display:block;background:#22c55e;height:100%;border-radius:inherit}
.nz-summary .nz-meter{width:80px;height:4px;margin-top:6px}
@media(max-width:960px){.nz-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}
@media(max-width:760px){.nz-summary{grid-template-columns:repeat(2,minmax(0,1fr))}.nz-summary small{font-size:10px}.nz-summary>div:nth-child(3){border:0}.nz-grid{grid-template-columns:repeat(3,minmax(0,1fr))}}
@media(max-width:540px){.nz-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.nz-months .nz-sheet{padding:14px}.nz-picker{margin-inline:auto}.nz-picker>.nz-option,.nz-picker>[aria-disabled]{padding-inline:clamp(5px,2vw,10px)!important}.nz-grid article{padding:10px}}
@media(max-width:340px){.nz-picker{border-radius:16px!important}.nz-summary small{font-size:10px}}
</style>
<script>
(()=>{
  'use strict';
  if(window.__nzYears || window.__nezhaDetailEnhancerFetchPatched) return;
  window.__nzYears=true;
  // 读实际尺寸，使滑块在换行、缩放和切换主题后仍对齐选中项。
  function slide(group,button){
    group.classList.toggle('nz-picked',!!button);
    if(!button) return;
    const a=group.getBoundingClientRect(),b=button.getBoundingClientRect();
    const coords={x:b.left-a.left-group.clientLeft,y:b.top-a.top-group.clientTop,w:b.width,h:b.height};
    for(const [key,n] of Object.entries(coords)) group.style.setProperty('--nz-'+key,n+'px');
  }
  const server=()=>location.pathname.match(/^\/server\/(\d+)\/?$/)?.[1];
  const duration=s=>[Math.floor(s/86400)+'d',Math.floor(s/3600)%24+'h',Math.floor(s/60)%60+'m'].filter(v=>!/^0[dh]$/.test(v)).join(' ');
  const add=(parent,tag,text)=>{
    const el=document.createElement(tag); el.textContent=text; parent.append(el); return el;
  };
  // daily 的日期已经按面板时区划分。首尾月份只统计查询窗口覆盖的秒数。
  function render(panel,data){
    const start=Date.parse(data.window_start),end=Date.parse(data.window_end);
    const offset=Number(data.tz_offset||0)*1000;
    const months=new Map();
    for(const day of data.daily){
      const key=day.date.slice(0,7);
      months.set(key,(months.get(key)||0)+Number(day.online_seconds));
    }
    panel.replaceChildren();
    const sec=Number(data.total_online_seconds);
    // 统计区与原生页面保持四项一致。最后活跃时间和日期按面板时区展示。
    const local=ts=>new Date(ts+offset).toISOString();
    const range=local(start).slice(0,10)+' – '+local(end).slice(0,10);
    const last=Date.parse(data.last_active);
    const active=Number.isFinite(last)&&last>0?local(last):'';
    const summary=add(panel,'div','');summary.className='nz-summary';
    function meter(parent,rate){
      const bar=add(parent,'div','');bar.className='nz-meter';
      bar.setAttribute('aria-hidden','true');
      add(bar,'i','').style.width=Math.min(100,Math.max(0,rate))+'%';
    }
    function stat(label,value,caption){
      const cell=add(summary,'div','');
      add(cell,'span',label);add(cell,'strong',value);
      if(caption) add(cell,'small',caption);else meter(cell,data.online_rate);
    }
    stat('在线率',Number(data.online_rate).toFixed(1)+'%');
    stat('累计在线',duration(sec),range);
    stat('累计离线',duration(Math.max(0,(end-start)/1000-sec)),range);
    stat('最后活跃',active.slice(11,19)||'—',active.slice(0,10)||'—');
    const sheet=add(panel,'section','');
    sheet.className='nz-sheet rounded-lg bg-card text-card-foreground shadow-md shadow-stone-200/50 ring ring-stone-200 dark:shadow-none dark:ring-stone-800';
    const title=add(sheet,'header','');add(title,'div','每月在线时长');
    add(title,'small','最近 '+data.days+' 天 · '+(data.timezone||'本地时间'));
    let year,grid;
    // 接口的零秒无法区分尚未接入与整月离线，保留原值并提示统计含义。
    for(const [key,seconds] of [...months].sort().reverse()){
      const [y,m]=key.split('-').map(Number);
      const left=Math.max(start,Date.UTC(y,m-1,1)-offset);
      const right=Math.min(end,Date.UTC(y,m,1)-offset);
      if(!(right>left)) continue;
      if(year!==y){
        year=y;add(sheet,'h4',year+' 年');grid=add(sheet,'div','');grid.className='nz-grid';
      }
      const rate=Math.min(100,seconds*100000/(right-left));
      const box=add(grid,'article',''),line=add(box,'div','');
      add(line,'b',m+' 月');add(line,'span',rate.toFixed(1)+'%');
      meter(box,rate);add(box,'b',duration(seconds));
      box.title=local(left).slice(0,10)+' – '+local(right-1).slice(0,10);
    }
    if(!grid) add(sheet,'p','暂无月度数据');
    else if([...months.values()].includes(0)){
      const note=add(sheet,'small','0% 表示没有在线记录，可能包含接入监控前的时间。');
      note.style.cssText='display:block;margin-top:14px';
    }
  }
  function mount(selector,id){
    const header=selector.parentElement, root=header.parentElement;
    selector.classList.add('nz-picker');
    const resize=new ResizeObserver(()=>slide(selector,buttons.find(b=>b.getAttribute('aria-pressed')==='true')));
    resize.observe(selector);
    const panel=add(root,'div',''); panel.className='nz-months'; panel.hidden=true;
    let current=null, limit=0;
    // 使用固定天数，和哪吒的 days 参数一致。上限由当前节点返回，不能从本次 days 推断。
    const buttons=[1,3,10].map(year=>{
      const b=add(selector,'button',year+' 年'); b.className='nz-option'; b.type='button'; b.disabled=true;
      b.value=year*365; b.onclick=()=>query(Number(b.value)); return b;
    });
    function update(reason=''){
      const guest=[...selector.children].some(el=>el.textContent.trim()==='7 天'&&el.getAttribute('aria-disabled')==='true');
      for(const b of buttons){
        b.disabled=!!reason||!!guest||Number(b.value)>limit;
        b.title=reason||(guest?'登录后可查看长周期':b.disabled?'当前上限为 '+limit+' 天':'查看最近 '+b.value+' 天');
      }
    }
    // 区分已经显示的周期与等待中的请求。等待时保持原内容和滚动条，不主动滚动页面。
    let shown=0,pending=0;
    function cancel(){
      current?.abort(); current=null; pending=0;
      buttons.forEach(b=>{
        if(b.hasAttribute('aria-busy')) b.title='查看最近 '+b.value+' 天';
        b.removeAttribute('aria-busy');
      });
    }
    function reset(){
      cancel(); shown=0;
      root.classList.remove('nz-year-view'); panel.hidden=true; panel.replaceChildren();
      slide(selector,null); buttons.forEach(b=>b.setAttribute('aria-pressed','false'));
    }
    // 先查一天确定上限。年视图加载失败时保留上一张有效报表。
    async function query(days){
      if(days===pending) return;
      cancel();
      if(days===shown) return;
      pending=days;
      const button=buttons.find(b=>+b.value===days);
      if(button){
        button.setAttribute('aria-busy','true');
        button.title='正在加载在线历史…';
      }
      const task=current=new AbortController();
      const timeout=setTimeout(()=>task.abort(),20000);
      const get=async url=>{
        const res=await fetch(url,{signal:task.signal,cache:'no-store'});
        if(!res.ok) throw Error();
        return res.json();
      };
      try{
        const body=await get('/api/v1/server/'+id+'/online-history?days='+days);
        if(task!==current||server()!==id) return;
        if(!body.success) throw Error();
        const d=body.data;
        const max=Number(d.max_days || (await get('/api/v1/setting')).data?.config?.online_stats_days);
        if(task!==current||server()!==id) return;
        limit=Number.isInteger(max)&&max>0?max:0;
        update(limit?'':'未获取到在线统计范围');
        if(!button||button.disabled||+d.days!==days) return;
        // 在文档外完成月卡构建。所有内容就绪后才一次性切换，可见区域不会短暂变空。
        const next=document.createDocumentFragment();
        render(next,d);
        panel.replaceChildren(next); panel.hidden=false;
        root.classList.add('nz-year-view'); shown=days;
        buttons.forEach(b=>b.setAttribute('aria-pressed',String(b===button)));
        slide(selector,button);
      }catch{
        if(task!==current||server()!==id) return;
        if(!button) update('无法读取在线统计范围，重新进入在线页重试');
        else button.title='读取失败，已保留原视图，点击重试';
      }finally{
        clearTimeout(timeout);
        if(task===current){current=null;pending=0;button?.removeAttribute('aria-busy');}
      }
    }
    // 即使月卡尚未显示，也必须取消迟到的年度响应。
    function native(e){
      const option=e.target.closest('[aria-disabled]');
      if(!option||option.parentElement!==selector||option.getAttribute('aria-disabled')==='true') return;
      if(shown||pending>1) reset();
      if(!limit) query(1);
    }
    selector.addEventListener('click',native,true); query(1);
    return ()=>{reset();selector.removeEventListener('click',native,true);resize.disconnect();buttons.forEach(b=>b.remove());selector.classList.remove('nz-picker');panel.remove()};
  }
  let previous,node,dispose;
  function sync(){
    const id=server(), selector=id&&document.querySelector('.server-info [data-testid=days-selector]');
    if(previous===selector&&node===id) return;
    dispose?.(); previous=selector; node=id;
    dispose=selector?mount(selector,id):null;
  }
  new MutationObserver(sync).observe(document.documentElement,{childList:true,subtree:true});sync();
})();
</script>

<!-- 详情页 · 使用原图表展示最近一小时，网速图仅在缺少中间刻度时补线。 -->

<script>
(()=>{
  'use strict';
  // 旧油猴在 document-start 安装。检测到它时避免双重监听和重复按钮。
  if(window.__nzCharts || window.__nezhaDetailEnhancerFetchPatched) return;
  window.__nzCharts=true;
  // 只在图表切换时访问当前主题的 QueryClient。前端结构不兼容时保留原图表。
  // 读实际尺寸，使滑块在换行、缩放和切换主题后仍对齐选中项。
  function slide(group,button){
    group.classList.toggle('nz-picked',!!button);
    if(!button) return;
    const a=group.getBoundingClientRect(),b=button.getBoundingClientRect();
    const coords={x:b.left-a.left-group.clientLeft,y:b.top-a.top-group.clientTop,w:b.width,h:b.height};
    for(const [key,n] of Object.entries(coords)) group.style.setProperty('--nz-'+key,n+'px');
  }
  function clientFor(el){
    const key=Object.keys(el).find(k=>k.startsWith('__reactFiber$'));
    for(let f=el[key];f;f=f.return){
      const c=f.memoizedProps?.client||f.memoizedProps?.value;
      if(c?.getQueryCache && c?.setQueryData) return c;
    }
  }
  function mount(group,id){
    const day=[...group.querySelectorAll('.rounded-full.px-3')].find(e=>e.textContent.trim()==='1 天');
    if(!day||group.textContent.includes('1 小时')) return;
    const client=clientFor(day);
    const btn=document.createElement('button'); btn.type='button'; btn.textContent='1 小时';
    btn.className='nz-option nz-hour';
    group.classList.add('nz-picker');
    const resize=new ResizeObserver(()=>{if(btn.getAttribute('aria-pressed')==='true') slide(group,btn)});
    resize.observe(group);
    btn.disabled=!client||!!day.closest('[aria-disabled=true],.cursor-not-allowed,.opacity-40');
    btn.title=btn.disabled?'请检查 TSDB、登录状态或主题兼容性':'显示最新采样之前的 60 分钟';
    let slot=day;while(slot.parentElement!==group) slot=slot.parentElement;
    group.insertBefore(btn,slot);
    // 只变更当前节点的图表缓存，不改写全局 fetch，也不裁剪累计流量。
    let unsubscribe,bridging=false,writing=false;
    const saved=new Map();
    function crop(query){
      const [kind,node,metric,period]=query.queryKey;
      const points=query.state.data;
      if(writing||kind!=='server-metrics'||String(node)!==id||period!=='1d'||/transfer/.test(metric)||!Array.isArray(points)||!points.length) return;
      const cut=Math.max(...points.map(p=>Number(p.ts)))-3600000;
      const subset=points.filter(p=>p.ts>=cut);
      if(!subset.length||subset.length===points.length) return;
      const updatedAt=query.state.dataUpdatedAt;
      writing=true;
      try{
        const shown=client.setQueryData(query.queryKey,subset,{updatedAt});
        saved.set(query,{points,shown,updatedAt});
      }finally{writing=false;}
    }
    function restore(){
      unsubscribe?.(); unsubscribe=null;
      // 仅还原本脚本裁剪过的版本，避免覆盖外部刚更新的数据。
      for(const [query,item] of saved){
        if(query.state.data===item.shown) client.setQueryData(query.queryKey,item.points,{updatedAt:item.updatedAt});
      }
      saved.clear();slide(group,null);btn.setAttribute('aria-pressed','false');
    }
    function native(e){if(!bridging&&e.target!==btn) restore();}
    group.addEventListener('click',native,true);
    btn.onclick=()=>{
      if(unsubscribe||btn.disabled) return;
      const cache=client.getQueryCache();
      unsubscribe=cache.subscribe(event=>{if(event.type==='updated'&&event.action.type==='success') crop(event.query)});
      cache.getAll().forEach(crop);
      bridging=true;try{day.click()}finally{bridging=false}
      slide(group,btn);btn.setAttribute('aria-pressed','true');
    };
    return ()=>{restore();group.removeEventListener('click',native,true);resize.disconnect();group.classList.remove('nz-picker');btn.remove()};
  }
  // 沿用 Recharts 原有的网格线和文字样式，缩放或量程变化时重新计算坐标。
  function midline(svg){
    const ticks=[...svg.querySelectorAll('text.recharts-cartesian-axis-tick-value:not(.nz-mid)')].filter(el=>/M\/s$/.test(el.textContent));
    const lines=[...svg.querySelectorAll('.recharts-cartesian-grid-horizontal line:not(.nz-mid)')];
    if(ticks.length!==2||lines.length<2){svg.querySelectorAll('.nz-mid').forEach(e=>e.remove());return;}
    const [a,b]=ticks;
    const y=(+a.getAttribute('y') + +b.getAttribute('y'))/2;
    const value=(parseFloat(a.textContent)+parseFloat(b.textContent))/2;
    if(!Number.isFinite(value)) return;
    function copy(template){
      const existing=svg.querySelector(template.localName+'.nz-mid');
      if(existing) return existing;
      const el=template.cloneNode(false);el.classList.add('nz-mid');template.parentNode.append(el);return el;
    }
    if(lines.length===2){
      const line=copy(lines[0]);
      for(const x of ['x1','x2']) line.setAttribute(x,lines[0].getAttribute(x));
      line.setAttribute('y1',y);line.setAttribute('y2',y);
    }else svg.querySelector('line.nz-mid')?.remove();
    const label=copy(a);label.setAttribute('y',y);label.setAttribute('dy','0.355em');
    const text=Number(value.toFixed(2))+'M/s';if(label.textContent!==text) label.textContent=text;
  }
  let last,node,dispose,frame;
  function sync(){
    frame=0;
    const id=location.pathname.match(/^\/server\/(\d+)\/?$/)?.[1];
    const group=id&&[...document.querySelectorAll('.server-info .rounded-full.bg-muted')].find(el=>el.textContent.includes('实时')&&el.textContent.includes('1 天'));
    if(group!==last||node!==id){dispose?.();last=group;node=id;dispose=group?mount(group,id):null;}
    if(group) document.querySelectorAll('.server-charts svg.recharts-surface').forEach(midline);
  }
  // 合并同一帧的 React 更新，避免重复创建按钮和图形。
  function schedule(){if(!frame) frame=requestAnimationFrame(sync);}
  new MutationObserver(schedule).observe(document.documentElement,{subtree:true,childList:true,characterData:true});
  window.addEventListener('resize',schedule);schedule();
})();
</script>
<!-- 哪吒详情增强结束 -->
