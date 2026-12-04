/** 用户出行助理：呈现一次父回复、任务索引与真实报价，普通文本不携带下单授权，状态机负责重连与恢复。 */
import {ChatState,quoteData} from "./chat-state.js";
import {h,button,card,field,value,submit,dialog,confirmAction,keyValue,note,badge} from "./dom.js";
import {INTENTS,VEHICLES,money,dateText,timestampText} from "./protocol.js";
import {safe,routeSummary} from "./ui.js";
import {orderDetail} from "./orders.js";

const REQUEST_STATUS={QUEUED:"正在排队",RUNNING:"正在处理",COMPLETED:"已回复",YIELDED:"已保存进度",WAITING_CONFIRMATION:"等待确认订单",FAILED:"处理失败",INTERRUPTED:"结果待核对",CANCELLED:"已停止"};
const TASK_STATUS={ACTIVE:"进行中",WAITING_CONFIRMATION:"待确认",COMPLETED:"已完成",CANCELLED:"已取消",QUARANTINED:"待核对"};

/** 页面只订阅当前身份的对话状态，离开时停止观察并保留原请求引用。 */
export function chatView(ctx){
  ctx.chatState ||= new ChatState(ctx);
  const model=ctx.chatState;
  const host=h("div",{className:"chat-page"}),messages=h("div",{className:"chat-scroll",role:"log","aria-label":"对话消息"}),side=h("aside",{className:"chat-side"}),banner=h("div"),status=h("div"),taskPicker=h("div");
  const composer=h("form",{className:"chat-composer"});
  const text=h("textarea",{name:"prompt",required:true,maxLength:8000,placeholder:"说说你的出行计划，或直接问一个问题…","aria-label":"发送给出行助理的消息",rows:2});
  const intent=field("本轮意图","intentHint",{options:[["","自动识别"],...Object.entries(INTENTS).filter(([key])=>!["COORDINATOR","DANGER","OTHER"].includes(key))]});
  const send=h("button",{type:"submit",className:"button primary"},"发送消息 ↑");
  const error=h("div",{className:"form-error",hidden:true,role:"alert"});
  composer.append(error,h("div",{className:"composer-box"},text,h("div",{className:"composer-tools"},h("small",{},"Enter 发送 · Shift + Enter 换行"),send)),h("div",{className:"composer-settings"},intent,taskPicker),h("p",{className:"composer-hint"},"助理可补全行程信息，订单需使用报价卡片单独确认。"));
  const newChat=button("新对话 ＋",safe(()=>model.newChat()),"secondary");
  const column=h("section",{className:"chat-column"},h("div",{className:"chat-heading"},h("div",{className:"assistant-title"},h("span",{className:"assistant-logo","aria-hidden":"true"},"✦"),h("div",{},h("strong",{},"TaxiAgent 出行助理"),h("small",{},"行程 · 天气 · 订单 · 客服"))),newChat),h("div",{className:"chat-banner"},banner,status),messages,composer);
  host.append(column,side);
  let frame=null,draftDialog=null;
  const schedule=()=>{if(frame===null)frame=requestAnimationFrame(()=>{frame=null;if(host.isConnected)render();});};
  model.attach(schedule);
  ctx.onLeave(()=>{model.detach();draftDialog?.element.close();if(frame!==null)cancelAnimationFrame(frame);});

  /** 表单只提交用户原话和选定来源；“好的”等普通文本不会附带确认 ID。 */
  composer.addEventListener("submit",async e=>{
    e.preventDefault();if(!composer.reportValidity()||model.busy)return;
    error.hidden=true;
    const prompt=text.value,selected=value(composer,"taskId")||null,waiting=[...model.tasks.values()].find(t=>t.intent==="ORDER"&&t.status==="WAITING_CONFIRMATION");
    send.disabled=true;
    try{
      const promise=model.send(prompt,{taskId:selected||waiting?.taskId||null,intentHint:value(composer,"intentHint")||null});
      text.value="";await promise;
    }catch(failure){
      if(failure.name!=="AbortError"){error.textContent=failure.message;error.hidden=false;if(!text.value)text.value=prompt;}
    }finally{send.disabled=model.busy;schedule();}
  });
  text.addEventListener("keydown",event=>{
    if(event.key==="Enter"&&!event.shiftKey&&!event.isComposing){event.preventDefault();composer.requestSubmit();}
  });
  const suggest=prompt=>{text.value=prompt;text.focus();};

  function bubble(role,content,meta=""){
    return h("div",{className:"bubble-row "+(role==="USER"?"user":"assistant")},h("div",{className:"bubble-avatar","aria-hidden":"true"},role==="USER"?"你":"✦"),h("div",{className:"bubble"},content,meta&&h("div",{className:"bubble-meta"},meta)));
  }
  /** 完整报价放在原生弹窗，详情独立滚动，操作区不随长消息移出屏幕。 */
  function showQuote(request,quote){
    const data=quoteData(quote.body),state=badge("等待你的确认","success");
    const details=h("div",{className:"draft-details"},state,routeSummary(data),h("div",{className:"row between"},h("span",{className:"muted"},"预估费用"),h("strong",{className:"amount"},money(data.estPrice))),h("div",{className:"divider"}),keyValue([["车型",VEHICLES[data.vehicleType]],["出发方式",data.isReservation===1?"预约出发":"现在出发"],["预约时间",dateText(data.scheduledTime)],["加急",data.isExpedited===1?"是":"否"],["预计里程",data.estDistance==null?"—":String(data.estDistance)+" km"],["预计时长",data.estTime==null?"—":String(data.estTime)+" 分钟"]]));
    const hint=h("p",{className:"draft-feedback-hint"}),actions=h("div",{className:"draft-footer"});
    const element=dialog("当前订单草稿",h("div",{className:"draft-dialog-content"},details,actions),"draft-dialog");
    element.setAttribute("aria-label","当前订单草稿");
    actions.append(
      button("确认下单",safe(async()=>{if(!model.confirmable(request,quote))throw new Error("报价已变化，请查看最新草稿");element.close();await model.feedback(request,quote,"确认这单");}),"primary"),
      button("修改这单",()=>{
        element.close();
        const form=h("form",{className:"form"},field("修改要求","prompt",{textarea:true,required:true,maxLength:8000,placeholder:"例如：起点改为学校北门"}));
        const d=dialog("修改当前订单草稿",form);
        submit(form,"提交修改",async()=>{const prompt=value(form,"prompt");if(!model.confirmable(request,quote))throw new Error("报价已变化，请先查看最新草稿");d.close();await model.feedback(request,quote,prompt);});
      },"secondary"),
      button("取消草稿",()=>{element.close();confirmAction("取消下单草稿","取消这份尚未创建订单的草稿。",()=>model.feedback(request,quote,"取消草稿"),true);},"text"),hint);
    draftDialog={element,request,quote,actions,hint,state};
    element.addEventListener("close",()=>{if(draftDialog?.element===element)draftDialog=null;},{once:true});
    refreshDraftDialog();
  }
  /** 弹窗打开期间仍核对当前任务，任务改变或新消息处理中不能继续确认旧报价。 */
  function refreshDraftDialog(){
    if(!draftDialog?.element.open||!draftDialog.quote)return;
    const {request,quote,actions,hint,state}=draftDialog,enabled=model.confirmable(request,quote);
    for(const b of actions.querySelectorAll("button"))b.disabled=!enabled;
    state.textContent=enabled?"等待你的确认":"历史报价";
    state.className="badge "+(enabled?"success":"neutral");
    hint.textContent=enabled?"确认后才创建订单；修改行程会重新估价。":model.busy?"正在处理新消息，完成后请核对最新报价。":"此报价已失效，请关闭后查看最新草稿。";
  }
  /** 未完成或隔离草稿只展示真实已填字段和缺项，不能从任务快照生成确认卡。 */
  function showIncompleteDraft(task){
    const f=task.facts,missing=[];
    if(!f.START_ADDRESS||!f.START_LAT||!f.START_LNG)missing.push("出发地");
    if(!f.END_ADDRESS||!f.END_LAT||!f.END_LNG)missing.push("目的地");
    if(!VEHICLES[f.VEHICLE_TYPE])missing.push("车型");
    if(!["0","1"].includes(f.IS_RESERVATION))missing.push("出发方式");
    if(!["0","1"].includes(f.IS_EXPEDITED))missing.push("是否加急");
    if(f.IS_RESERVATION==="1"&&!f.SCHEDULED_TIME)missing.push("预约时间");
    const details=h("div",{className:"draft-details"},badge(TASK_STATUS[task.status]||task.status,task.status==="QUARANTINED"?"warning":"info"),keyValue([["出发地",f.START_ADDRESS||"待补充"],["目的地",f.END_ADDRESS||"待补充"],["车型",VEHICLES[f.VEHICLE_TYPE]||"待补充"],["预估费用",f.EST_PRICE?money(f.EST_PRICE):"尚未估价"],["出发方式",f.IS_RESERVATION==="1"?"预约出发":f.IS_RESERVATION==="0"?"现在出发":"待补充"],["预约时间",dateText(f.SCHEDULED_TIME)],["加急",f.IS_EXPEDITED==="1"?"是":f.IS_EXPEDITED==="0"?"否":"待补充"]]),task.status==="QUARANTINED"?note("这次下单处理结果待核对，暂不能确认。请先从我的订单核对业务记录。","warning"):note(missing.length?"还需补充："+missing.join("、")+"。":"尚未生成有效报价，请继续补充行程。"));
    const actions=h("div",{className:"draft-footer"}),element=dialog("当前订单草稿",h("div",{className:"draft-dialog-content"},details,actions),"draft-dialog");
    element.setAttribute("aria-label","当前订单草稿");
    actions.append(button("关闭",()=>element.close(),"secondary"));
    if(task.status==="ACTIVE")actions.append(button("继续补充",()=>{element.close();text.focus();},"primary"));
    if(task.status==="QUARANTINED")actions.append(button("查看我的订单",()=>{element.close();location.hash="/orders";},"primary"));
    draftDialog={element};
    element.addEventListener("close",()=>{if(draftDialog?.element===element)draftDialog=null;},{once:true});
  }
  /** 固定入口优先使用已提交的有效报价；恢复后没有确认事件时只读查询原草稿。 */
  async function openDraft(task){
    if(task.status==="QUARANTINED"){showIncompleteDraft(task);return;}
    let current=model.quoteFor(task.taskId);
    if(!current||!model.confirmable(current.request,current.quote)){
      await model.viewDraft(task.taskId);current=model.quoteFor(task.taskId);
    }
    if(current&&model.confirmable(current.request,current.quote))showQuote(current.request,current.quote);
    else showIncompleteDraft(model.tasks.get(task.taskId));
  }
  /** 消息里的报价保留简短摘要，完整详情和反馈共用显眼的弹窗入口。 */
  function quoteCard(request,quote){
    let data;
    try{data=quoteData(quote.body);}catch(error){return note(error.message+"，请查看当前下单草稿重新展示。","warning");}
    const enabled=model.confirmable(request,quote);
    return h("section",{className:"quote-card"},h("div",{className:"row between"},h("strong",{},enabled?"订单报价已准备":"历史报价"),h("strong",{className:"amount"},money(data.estPrice))),routeSummary(data),button(enabled?"查看并确认":"查看历史报价",()=>showQuote(request,quote),enabled?"primary":"secondary",{disabled:model.busy}));
  }
  function renderMessages(){
    const nearBottom=messages.scrollHeight-messages.scrollTop-messages.clientHeight<120;
    const nodes=[],chat=model.active;
    if(!chat||(!chat.requests.length&&!chat.messages.length)){
      nodes.push(h("div",{className:"chat-welcome"},h("div",{className:"welcome-emblem","aria-hidden":"true"},"✦"),h("h2",{},"今天想去哪里？"),h("p",{},"告诉我你的出发地和目的地。",h("br"),"也可以查询天气、出行规则或处理订单问题。"),
        h("div",{className:"suggestions"},[["⌖","帮我安排一次出行","我想打车，请帮我规划行程"],["☀","看看目的地天气","帮我查询今天北京的天气"],["▤","查询我的订单","查询我最近的订单"],["☏","了解取消规则","司机接单后可以取消吗？"]].map(([icon,label,prompt])=>h("button",{type:"button",className:"suggestion",onclick:()=>suggest(prompt)},icon+"  "+label)))));
    }else{
      for(const m of chat.messages)nodes.push(bubble(m.role,m.content,INTENTS[m.intent]||""));
      for(const request of chat.requests){
        const journal=model.journal(request),state=journal.staged,committed=journal.committed;
        nodes.push(bubble("USER",request.body.prompt,timestampText(request.createdAt)));
        const content=h("div",{},state.text?h("span",{},state.text):h("span",{className:"muted"},request.rejected?"请求未被接受":REQUEST_STATUS[state.status]||"正在读取回复"));
        if(state.plan?.steps&&Array.isArray(state.plan.steps))content.append(h("div",{className:"task-plan"},state.plan.steps.slice(0,4).map(step=>badge(INTENTS[step.intent]||"处理步骤","info"))));
        if(state.tools.length)content.append(h("div",{className:"tool-progress"},!journal.finished()&&model.currentRequest===request&&h("span",{className:"spinner","aria-hidden":"true"}),state.tools.at(-1)));
        if(committed.error)content.append(note(committed.error,"error"));
        if(request.observationError)content.append(note(request.observationError,request.rejected?"error":"warning"));
        for(const quote of committed.quotes)content.append(quoteCard(request,quote));
        if(request.uncertain)content.append(h("div",{className:"quote-actions"},button("继续观察原请求",safe(()=>model.retry(request)),"secondary",{disabled:model.busy}),button("核对原提交",()=>confirmAction("核对原提交","按原消息与原请求编号核对结果，不改变提交内容。",()=>model.retry(request,true)),"text",{disabled:model.busy})));
        nodes.push(bubble("ASSISTANT",content,request.rejected?"提交未接受":state.accepted?REQUEST_STATUS[state.status]:""));
      }
    }
    messages.replaceChildren(...nodes);
    if(nearBottom)messages.scrollTop=messages.scrollHeight;
  }
  function renderSide(){
    const tasks=[...model.tasks.values()];
    const taskList=tasks.length?h("div",{},tasks.slice(-12).map(t=>h("div",{className:"task-item"},h("div",{},h("strong",{},INTENTS[t.intent]||"任务"),h("div",{className:"id-text"},TASK_STATUS[t.status]||t.status)),t.orderId?button("查看订单",safe(()=>orderDetail(ctx,t.orderId)),"text"):t.intent==="ORDER"&&["ACTIVE","WAITING_CONFIRMATION","QUARANTINED"].includes(t.status)?button("查看草稿",safe(()=>openDraft(t)),"text",{disabled:model.busy||!model.tasksReady}):badge(TASK_STATUS[t.status]||t.status)))):
      h("p",{className:"subtitle"},model.busy?"正在读取任务…":"开始对话后显示本会话任务。");
    side.replaceChildren(card("本轮与历史任务",taskList),card("此标签页的对话",h("div",{},model.chats.slice().reverse().map(chat=>h("button",{type:"button",className:"chat-session"+(chat===model.active?" active":""),disabled:model.busy,onclick:safe(()=>model.select(chat.id))},h("span",{},chat.title),h("small",{},timestampText(chat.createdAt)))))),h("p",{className:"system-note"},"最近会话引用保存在当前标签页。未完成的下单会话可以从服务器恢复。"));
    const chosen=value(composer,"taskId");
    const select=field("引用任务","taskId",{options:[["","当前上下文"],...tasks.filter(t=>t.intent!=="COORDINATOR").map(t=>[t.taskId,(INTENTS[t.intent]||t.intent)+" · "+(TASK_STATUS[t.status]||t.status)])]});
    if(tasks.some(t=>t.taskId===chosen))select.querySelector("select").value=chosen;
    taskPicker.replaceChildren(select);
  }
  function render(){
    newChat.disabled=model.busy;send.disabled=model.busy;
    banner.replaceChildren(model.notice?note(model.notice,model.notice.includes("未")?"warning":"info"):h("span"));
    const draft=model.draft();
    if(model.restorable&&!draft)banner.append(h("div",{className:"restore-banner"},h("span",{},"有一段未完成的下单会话。"),button("恢复会话",safe(()=>model.restore()),"text",{disabled:model.busy})));
    if(draft)banner.append(h("section",{className:"current-draft","aria-label":"当前订单草稿"},h("div",{className:"draft-summary"},h("strong",{},"当前订单草稿"),h("span",{},(draft.facts.START_ADDRESS||"出发地待补充")+" → "+(draft.facts.END_ADDRESS||"目的地待补充")),h("small",{},(TASK_STATUS[draft.status]||draft.status)+(draft.facts.EST_PRICE?" · "+money(draft.facts.EST_PRICE):" · 尚未估价"))),button(draft.status==="WAITING_CONFIRMATION"?"查看并确认":draft.status==="QUARANTINED"?"查看状态":"查看草稿",safe(()=>openDraft(draft)),"primary",{disabled:model.busy||!model.tasksReady})));
    const current=model.currentRequest?model.journal(model.currentRequest).staged:null;
    status.replaceChildren(model.busy?h("div",{className:"chat-state"},h("span",{},current?.accepted?REQUEST_STATUS[current.status]||"正在观察":"正在读取对话…"),current?.accepted&&!["COMPLETED","WAITING_CONFIRMATION","CANCELLED"].includes(current.status)&&button("请求停止",()=>confirmAction("请求停止","停止后仍需核对已发出的订单或工单操作。",()=>model.stop()),"text")):h("span"));
    renderMessages();renderSide();refreshDraftDialog();
  }
  queueMicrotask(render);
  return host;
}
