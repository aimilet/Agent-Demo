/** 对话状态机：保存原请求引用、按游标提交事件、仅只读重连，并以最新任务和报价身份控制确认。 */
import {EventJournal,INTENTS,opaqueId,longId,textField,coordinate,localDateTime} from "./protocol.js";

/** 确认卡片必须含真实路线、车型和费用，不能从缺字段的任务快照拼造授权。 */
export function quoteData(body){
  if(!body||typeof body!=="object"||Array.isArray(body))throw new Error("报价内容不完整");
  const vehicleType=Number(body.VEHICLE_TYPE),price=Number(body.EST_PRICE);
  const seconds=body.EST_TIME==null?null:Number(body.EST_TIME);
  if(seconds!==null&&(!["string","number"].includes(typeof body.EST_TIME)||String(body.EST_TIME).trim()===""||!Number.isFinite(seconds)||seconds<0))throw new Error("报价预计时长不正确");
  if(!["0","1"].includes(String(body.IS_RESERVATION))||!["0","1"].includes(String(body.IS_EXPEDITED)))throw new Error("报价缺少出发方式或加急设置");
  if(String(body.IS_RESERVATION)==="1"&&!localDateTime(String(body.SCHEDULED_TIME||"").replace(" ","T")))throw new Error("预约报价缺少有效出发时间");
  if(![1,2,3].includes(vehicleType)||body.EST_PRICE==null||body.EST_PRICE===""||!Number.isFinite(price)||price<0)throw new Error("报价缺少车型或费用");
  coordinate(body.START_LAT,true);coordinate(body.START_LNG);coordinate(body.END_LAT,true);coordinate(body.END_LNG);
  return {startAddress:textField(body.START_ADDRESS,"报价起点",255),endAddress:textField(body.END_ADDRESS,"报价终点",255),vehicleType,estPrice:body.EST_PRICE,
    // EST_TIME 保存秒数，界面分钟与后端 TimeUtil.getMinutes 的整数换算保持一致。
    isReservation:Number(body.IS_RESERVATION),isExpedited:Number(body.IS_EXPEDITED),scheduledTime:body.SCHEDULED_TIME||null,estDistance:body.EST_DISTANCE_KM??null,estTime:seconds===null?null:Math.floor(seconds/60)};
}
export function validTask(p){
  if(!p||typeof p!=="object"||!["ACTIVE","WAITING_CONFIRMATION","COMPLETED","CANCELLED","QUARANTINED"].includes(p.status)||!Object.hasOwn(INTENTS,p.intent))throw new Error("任务快照格式不正确");
  if(!p.facts||typeof p.facts!=="object"||Array.isArray(p.facts)||Object.keys(p.facts).length>32||Object.values(p.facts).some(v=>typeof v!=="string"||v.length>1024))throw new Error("草稿字段格式不正确");
  opaqueId(p.taskId,"任务标识",36);longId(p.version,"草稿版本",true);
  if(p.confirmationId)opaqueId(p.confirmationId,"报价标识");
  if(p.orderId)longId(p.orderId,"订单号");
  if(p.referenceTaskId)opaqueId(p.referenceTaskId,"引用任务",36);
  return structuredClone(p);
}
/** 旧版本、已结束/隔离任务或尚未提交 cursor 的卡片都不能发出确认。 */
export function canConfirm(quote,tasks){
  try{
    const task=tasks.get(opaqueId(quote.taskId,"订单任务",36));
    quoteData(quote.body);opaqueId(quote.confirmationId,"报价标识");longId(quote.version,"报价版本",true);
    return !!task&&task.intent==="ORDER"&&task.status==="WAITING_CONFIRMATION"&&task.confirmationId===quote.confirmationId&&String(task.version)===String(quote.version);
  }catch{return false;}
}
function savedRequest(input){
  if(!input||typeof input!=="object"||!["c","r"].includes(input.kind))throw new Error("本地请求引用不正确");
  const body={prompt:textField(input.body?.prompt,"历史消息",8000,true,true),requestId:opaqueId(input.body?.requestId)};
  if(input.body.taskId)body.taskId=opaqueId(input.body.taskId,"任务标识",36);
  if(input.body.confirmationId)body.confirmationId=opaqueId(input.body.confirmationId);
  if(input.body.intentHint){
    if(!Object.hasOwn(INTENTS,input.body.intentHint)||input.body.intentHint==="COORDINATOR")throw new Error("历史意图标签不正确");
    body.intentHint=input.body.intentHint;
  }
  if(input.kind==="r"&&!body.confirmationId)throw new Error("历史确认请求缺少报价身份");
  return {kind:input.kind,body,createdAt:Number.isSafeInteger(input.createdAt)?input.createdAt:Date.now(),rejected:input.rejected===true};
}
function savedChat(input){
  const id=opaqueId(input.id,"会话编号",36),seen=new Set();
  const requests=Array.isArray(input.requests)?input.requests.slice(-40).map(savedRequest).filter(r=>{if(seen.has(r.body.requestId))return false;seen.add(r.body.requestId);return true;}):[];
  const messages=Array.isArray(input.messages)?input.messages.slice(-100).filter(m=>m&&["USER","ASSISTANT"].includes(m.role)&&typeof m.content==="string"&&m.content.length<=1000000).map(m=>({role:m.role,content:m.content,taskId:m.taskId||null,intent:m.intent||null})):[];
  return {id,title:String(input.title||"新对话").slice(0,60),createdAt:Number.isSafeInteger(input.createdAt)?input.createdAt:Date.now(),requests,messages};
}

/** 状态保存在当前身份上下文；页面卸载只停止观察，原提交可以继续核对。 */
export class ChatState {
  constructor(ctx){
    this.ctx=ctx;this.chats=[];this.active=null;this.journals=new Map();this.tasks=new Map();this.tasksReady=false;this.busy=false;this.notice="";this.restorable=false;this.observeController=null;this.listener=()=>{};this.epoch=0;this.currentRequest=null;
    for(const item of ctx.session.chats()){try{const chat=savedChat(item);if(!this.chats.some(c=>c.id===chat.id))this.chats.push(chat);}catch{this.notice="部分本地会话引用无法读取，请使用未完成会话恢复。";}}
    const selected=ctx.session.read(ctx.session.key("active-chat"));
    this.active=this.chats.find(c=>c.id===selected)||this.chats.at(-1)||null;
  }
  persist(){this.ctx.session.saveChats(this.chats);this.ctx.session.write(this.ctx.session.key("active-chat"),this.active?.id||null);}
  emit(){this.listener();}
  attach(listener){this.listener=listener;const epoch=this.epoch;queueMicrotask(()=>{if(epoch!==this.epoch)return;this.load().catch(e=>this.fail(e));this.checkRestore().catch(e=>this.fail(e));});}
  detach(){this.epoch++;this.observeController?.abort();this.observeController=null;this.busy=false;this.currentRequest=null;this.tasksReady=false;this.listener=()=>{};}
  fail(error){if(error.name!=="AbortError"){this.notice=error.message||"对话读取失败";this.emit();}}
  journal(request){
    const id=request.body.requestId;
    if(!this.journals.has(id))this.journals.set(id,new EventJournal(id));
    return this.journals.get(id);
  }
  async checkRestore(){
    const epoch=this.epoch,data=await this.ctx.api.send("GET","/chat/v2/restore");
    if(epoch!==this.epoch)return;
    this.restorable=data===true;this.emit();
  }
  async newChat(){
    if(this.busy)throw new Error("请先等待当前回复，或停止后核对");
    const epoch=this.epoch;this.busy=true;this.emit();
    try{
      const id=opaqueId(await this.ctx.api.send("POST","/chat/v2/newuuid"),"会话编号",36);
      if(epoch!==this.epoch)throw new DOMException("页面已离开","AbortError");
      this.active={id,title:"新对话",createdAt:Date.now(),requests:[],messages:[]};
      this.chats.push(this.active);this.chats=this.chats.slice(-20);this.tasks.clear();this.tasksReady=true;this.notice="";this.persist();
    }finally{if(epoch===this.epoch){this.busy=false;this.emit();}}
  }
  async select(id){
    if(this.busy)throw new Error("请先等待当前回复，或停止后核对");
    const next=this.chats.find(c=>c.id===id);if(!next)throw new Error("会话不存在");
    const listener=this.listener;this.detach();this.listener=listener;this.active=next;this.tasks.clear();this.persist();this.notice="";return this.load();
  }
  async loadTasks(){
    if(!this.active)return;
    if(!this.active.requests.length&&!this.active.messages.length){this.tasks=new Map();this.tasksReady=true;return;}
    const epoch=this.epoch,id=this.active.id,list=await this.ctx.api.send("GET","/chat/v2/tasks/"+encodeURIComponent(id));
    if(epoch!==this.epoch||id!==this.active?.id)return;
    if(!Array.isArray(list)||list.length>32)throw new Error("任务列表格式不正确");
    this.tasks=new Map(list.map(task=>{const checked=validTask(task);return[checked.taskId,checked];}));this.tasksReady=true;this.emit();
  }
  async load(){
    if(!this.active){this.emit();return;}
    if(this.busy)return;
    const epoch=this.epoch;
    this.busy=true;this.tasksReady=false;this.emit();
    try{
      for(const request of this.active.requests){
        if(epoch!==this.epoch)break;
        const journal=this.journal(request);
        if(!request.rejected&&!journal.finished())await this.observe(request,false);
      }
      if(epoch===this.epoch)await this.loadTasks();
    }finally{if(epoch===this.epoch){this.busy=false;this.currentRequest=null;this.emit();}}
  }
  /** 请求引用先保存再发送；自动恢复永远 GET，明确的原提交重试仍复用同一请求 ID 和内容。 */
  async send(prompt,{kind="c",taskId=null,confirmationId=null,intentHint=null}={}){
    if(this.busy)throw new Error("当前回复正在处理中，请稍候");
    if(!this.active)await this.newChat();
    const body={prompt:textField(prompt,"消息",8000,true,true),requestId:crypto.randomUUID()};
    if(taskId)body.taskId=opaqueId(taskId,"任务标识",36);
    if(confirmationId)body.confirmationId=opaqueId(confirmationId,"报价标识");
    if(intentHint){if(!Object.hasOwn(INTENTS,intentHint)||intentHint==="COORDINATOR")throw new Error("意图标签不正确");body.intentHint=intentHint;}
    if(kind==="r"&&!confirmationId)throw new Error("反馈需要最新报价");
    const request=savedRequest({kind,body,createdAt:Date.now()});
    this.active.requests.push(request);
    if(this.active.requests.length>40)this.active.requests.shift();
    if(this.active.title==="新对话")this.active.title=body.prompt.slice(0,28);
    this.persist();this.notice="";this.tasksReady=false;this.busy=true;this.emit();
    const epoch=this.epoch;
    try{await this.observe(request,true);if(epoch===this.epoch){await this.loadTasks();await this.checkRestore();}}
    finally{if(epoch===this.epoch){this.busy=false;this.currentRequest=null;this.emit();}}
  }
  async retry(request,resubmit=false){
    if(this.busy)throw new Error("当前对话正在观察中");
    const epoch=this.epoch;this.busy=true;this.tasksReady=false;this.notice="";this.emit();
    try{
      await this.observe(request,resubmit);
      if(epoch===this.epoch)await this.loadTasks();
    }finally{if(epoch===this.epoch){this.busy=false;this.currentRequest=null;this.emit();}}
  }
  async observe(request,submit){
    const epoch=this.epoch,chatId=this.active.id;
    if(submit)this.journals.set(request.body.requestId,new EventJournal(request.body.requestId));
    const journal=this.journal(request);
    this.observeController?.abort();
    const controller=new AbortController();this.observeController=controller;this.currentRequest=request;
    for(let attempt=0;attempt<3;attempt++){
      if(epoch!==this.epoch)return;
      journal.rollback();this.emit();
      let initialError="";
      try{
        await this.ctx.api.stream(attempt===0&&submit?"POST":"GET",attempt===0&&submit?"/chat/v2/"+request.kind+"/"+encodeURIComponent(chatId):"/chat/v2/requests/"+request.body.requestId+"?after="+journal.cursor,attempt===0&&submit?request.body:undefined,event=>{
          if(epoch!==this.epoch)return;
          if(event.type==="error")initialError=String(event.payload||"请求未完成").slice(0,1000);
          const committed=journal.apply(event);
          if(committed)for(const p of Object.values(journal.committed.tasks)){const t=validTask(p);this.tasks.set(t.taskId,t);}
          this.emit();
        },controller.signal);
        if(epoch!==this.epoch)return;
        if(journal.finished()){request.rejected=false;request.observationError="";request.uncertain=false;this.persist();return;}
        if(initialError&&!journal.staged.accepted){
          request.rejected=attempt===0&&submit;request.uncertain=!request.rejected;request.observationError=initialError;journal.rollback();this.persist();this.emit();return;
        }
        throw new Error("尚未收到完整终态事件");
      }catch(error){
        journal.rollback();
        if(error.name==="AbortError"||epoch!==this.epoch)return;
        if(error.code===401||error.code===403)return;
        if(attempt===0&&submit&&error.code>=400&&error.code<500){
          request.rejected=true;request.observationError=error.message;this.persist();this.emit();return;
        }
        request.uncertain=true;request.observationError=error.message||"事件连接中断";this.emit();
        if(attempt<2)await new Promise(resolve=>{const timer=setTimeout(resolve,(attempt+1)*500);controller.signal.addEventListener("abort",()=>{clearTimeout(timer);resolve();},{once:true});});
      }
    }
    this.persist();
  }
  latestQuote(request,quote){
    let last=null;
    for(const r of this.active?.requests||[])for(const q of this.journal(r).committed.quotes)if(q.taskId===quote.taskId)last={request:r,quote:q};
    return last?.request===request&&last.quote===quote;
  }
  /** 草稿入口始终读取本会话任务；隔离任务可以查看状态，不能生成确认授权。 */
  draft(){return [...this.tasks.values()].find(t=>t.intent==="ORDER"&&["ACTIVE","WAITING_CONFIRMATION","QUARANTINED"].includes(t.status))||null;}
  /** 只选择完整 cursor 已提交的确认事件，任务 facts 仅用于展示，不能拼造报价。 */
  quoteFor(taskId){
    let result=null;
    for(const request of this.active?.requests||[])for(const quote of this.journal(request).committed.quotes)if(quote.taskId===taskId)result={request,quote};
    return result;
  }
  /** 明确的查看入口通过服务端只读查询重发原报价身份，不携带 confirmationId。 */
  async viewDraft(taskId){
    const task=this.tasks.get(opaqueId(taskId,"订单任务",36));
    if(!task||task.intent!=="ORDER"||!["ACTIVE","WAITING_CONFIRMATION"].includes(task.status))throw new Error("该草稿无法继续，请查看任务状态");
    return this.send("查看当前下单草稿",{taskId,intentHint:"ORDER_QUERY"});
  }
  confirmable(request,quote){return this.tasksReady&&!this.busy&&this.latestQuote(request,quote)&&canConfirm(quote,this.tasks);}
  async feedback(request,quote,prompt){
    if(!this.confirmable(request,quote))throw new Error("该报价已失效，请刷新任务并查看最新草稿");
    return this.send(prompt,{kind:"r",taskId:quote.taskId,confirmationId:quote.confirmationId});
  }
  async stop(){
    if(!this.currentRequest)return;
    await this.ctx.api.send("POST","/chat/v2/requests/"+this.currentRequest.body.requestId+"/cancel");
    this.notice="已请求停止；已发出的业务操作请核对订单或工单结果。";this.emit();
  }
  async restore(){
    if(this.busy)throw new Error("请先等待当前回复");
    const epoch=this.epoch;this.busy=true;this.tasksReady=false;this.emit();
    let waitingTaskId=null;
    try{
      const result=await this.ctx.api.send("POST","/chat/v2/restore");
      if(epoch!==this.epoch)return;
      if(!result||!Array.isArray(result.messages)||!Array.isArray(result.tasks)||result.tasks.length>32)throw new Error("会话恢复响应不正确");
      const chat=savedChat({id:result.chatId,title:"恢复的下单会话",messages:result.messages,requests:[],createdAt:Date.now()});
      this.chats=this.chats.filter(c=>c.id!==chat.id);this.chats.push(chat);this.active=chat;
      this.tasks=new Map(result.tasks.map(p=>{const task=validTask(p);return[task.taskId,task];}));this.tasksReady=true;this.restorable=false;
      const draft=this.draft();
      if(draft?.status==="WAITING_CONFIRMATION")waitingTaskId=draft.taskId;
      this.notice=draft?.status==="QUARANTINED"?"已恢复会话。该下单处理结果待核对，暂没有可确认的报价。":"已恢复未完成会话，当前草稿显示在聊天顶部。";this.persist();
    }finally{if(epoch===this.epoch){this.busy=false;this.emit();}}
    // 恢复消息没有原请求的确认事件；仅对有效待确认任务发出新的只读查看请求，不重放订单写操作。
    if(epoch===this.epoch&&waitingTaskId)await this.viewDraft(waitingTaskId);
  }
}
