/** 工单工作区：用户提交、补充、撤销与评价，后台按真实处理人认领、回复、结单和分配。 */
import {h,heading,card,field,value,submit,button,dialog,confirmAction,empty,table,pagination,keyValue,note,toast,badge} from "./dom.js";
import {TICKET_STATUS,TICKET_TYPES,longId,opaqueId,textField,dateText} from "./protocol.js";
import {routes,query} from "./api.js";
import {resource,safe,pageData,requireTrue,ticketBadge} from "./ui.js";
import {ticketBody,createOnce,pendingCreation,choice} from "./creation.js";
import {orderDetail} from "./orders.js";

const priority=code=>badge(({1:"普通",2:"紧急",3:"特急"})[code]||"—",code>1?"warning":"neutral");
export function ticketColumns(ctx,refresh){
  return [
    {label:"工单",render:t=>h("div",{},h("div",{className:"cell-title"},t.title),h("div",{className:"id-text"},t.ticketId))},
    {label:"类型",render:t=>TICKET_TYPES[t.ticketType]||"—"},
    {label:"状态",render:t=>ticketBadge(t.ticketStatus)},
    {label:"优先级",render:t=>priority(t.priority)},
    {label:"处理人",render:t=>t.handlerId||"待分配"},
    {label:"提交时间",render:t=>dateText(t.createdAt)},
    {label:"操作",render:t=>button("查看工单",safe(()=>ticketDetail(ctx,t.ticketId,refresh)),"text")},
  ];
}

/** 后台处理按钮只能由当前处理人使用；管理员调配是独立操作，不假设管理员天然拥有处理权。 */
export async function ticketDetail(ctx,id,refresh=async()=>{}){
  const t=await ctx.api.send("GET",routes.ticket(id));
  if(!t)throw new Error("工单不存在");
  const ticketId=opaqueId(t.ticketId,"工单号",16),staff=["ADMIN","SUPPORT"].includes(ctx.profile.role),owner=String(t.userId)===String(ctx.profile.userId),handler=String(t.handlerId)===String(ctx.profile.userId),open=[0,1,2].includes(t.ticketStatus);
  const body=h("div",{},h("div",{className:"row"},ticketBadge(t.ticketStatus),priority(t.priority)),h("h3",{className:"detail-title"},t.title),
    h("p",{className:"body-text"},t.content),h("div",{className:"divider"}),
    keyValue([["工单号",t.ticketId],["问题类型",TICKET_TYPES[t.ticketType]],["发起人",t.userId],["处理人",t.handlerId||"待分配"],["关联订单",t.orderId||"未关联"],["提交时间",dateText(t.createdAt)]]));
  if(t.orderId)body.append(button("查看关联订单",safe(()=>orderDetail(ctx,t.orderId)),"text"));
  if(t.processResult)body.append(note("处理结果："+t.processResult));
  body.append(h("div",{className:"divider"}),h("h3",{},"沟通记录"));
  const history=Array.isArray(t.chatHistory)?t.chatHistory:[];
  body.append(history.length?h("div",{className:"message-history"},history.map(m=>h("div",{className:"ticket-message "+(m.senderRole===3?"staff":m.senderRole===0?"system":"")},h("div",{className:"message-heading"},h("span",{},m.senderRoleDesc||({0:"系统",1:"乘客",2:"司机",3:"客服"})[m.senderRole]||"参与人"),h("time",{},dateText(m.createdAt))),h("p",{className:"body-text"},m.content)))):h("p",{className:"subtitle"},"暂无沟通记录。"));
  const d=dialog("工单详情",body,"large");
  const done=async(message,reopen=false)=>{d.close();toast(message);await refresh();if(reopen)await ticketDetail(ctx,ticketId,refresh);};
  const toolbar=h("div",{className:"toolbar detail-actions"});
  if(staff&&t.ticketStatus===0)toolbar.append(button("认领工单",()=>confirmAction("认领工单","将此工单分配给你，并进入处理状态。",async()=>{
    requireTrue(await ctx.api.send("POST","/ticket/admin/assign/"+ticketId));await done("工单已认领",true);
  }),"primary"));
  if(staff&&handler&&[1,2].includes(t.ticketStatus))toolbar.append(button("回复 / 处理",()=>{
    const form=h("form",{className:"form"},field("处理方式","actionType",{options:t.ticketStatus===2?[["REPLY","回复消息"]]:[["REPLY","回复消息"],["RESOLVE","处理完成，等待用户确认"],["TRANSFER","退回待分配"],["REJECT","驳回并关闭"]]}),
      field("处理意见","content",{textarea:true,required:true,maxLength:1536,placeholder:"向用户说明处理进展"}));
    const input=form.elements.namedItem("content");
    form.elements.namedItem("actionType").addEventListener("change",()=>{const action=value(form,"actionType");input.maxLength=action==="RESOLVE"?512:action==="REJECT"?508:1536;});
    const actionDialog=dialog("处理工单",form);
    submit(form,"提交处理",async()=>{
      const actionType=value(form,"actionType"),limit=actionType==="RESOLVE"?512:actionType==="REJECT"?508:1536;
      if(!["REPLY","RESOLVE","TRANSFER","REJECT"].includes(actionType))throw new Error("处理方式不正确");
      requireTrue(await ctx.api.send("POST","/ticket/admin/process",{ticketId,actionType,content:textField(value(form,"content"),"处理意见",limit,true,true)}));
      actionDialog.close();await done("处理意见已提交",true);
    });
  },"primary"));
  if(ctx.profile.role==="ADMIN"&&open)toolbar.append(button(t.ticketStatus===0?"分配客服":"重新分配",()=>{
    const form=h("form",{className:"form"},field("处理人账号 ID","handlerId",{required:true,maxLength:19,inputMode:"numeric",hint:"可从下面的客服列表选择，也可填写管理员账号 ID"}));
    const candidates=h("div");form.append(candidates);
    const assign=dialog("分配工单",form);
    ctx.api.send("POST","/user/admin/support/page",{current:1,size:100}).then(data=>{
      if(!form.isConnected||!Array.isArray(data?.records))return;
      const picker=field("选择客服","support",{options:[["","选择客服"],...data.records.map(p=>[longId(p.userId),p.userName])]});
      picker.querySelector("select").addEventListener("change",e=>{if(e.target.value)form.elements.namedItem("handlerId").value=e.target.value;});candidates.append(picker);
    }).catch(error=>{if(error.name!=="AbortError"&&form.isConnected)candidates.append(note(error.message,"error"));});
    submit(form,"确认分配",async()=>{
      const handlerId=longId(value(form,"handlerId"),"处理人账号 ID");
      requireTrue(await ctx.api.send("POST","/ticket/admin/"+(t.ticketStatus===0?"assign":"reassign")+"/"+ticketId+query({handlerId})));
      assign.close();await done("工单已分配",true);
    });
  }));
  if(owner&&!staff&&open){
    toolbar.append(button("补充信息",()=>{
      const form=h("form",{className:"form"},field("补充内容","content",{textarea:true,required:true,maxLength:1536}));
      const append=dialog("补充工单信息",form);
      submit(form,"发送补充",async()=>{
        requireTrue(await ctx.api.send("POST","/ticket/my/append",{ticketId,content:textField(value(form,"content"),"补充内容",1536,true,true)}));
        append.close();await done("信息已补充",true);
      });
    }),button("撤销工单",()=>confirmAction("撤销工单","工单撤销后将关闭，后续问题可以重新提交。",async()=>{
      requireTrue(await ctx.api.send("POST","/ticket/cancel/"+ticketId));await done("工单已撤销");
    },true),"danger"));
    if(t.ticketStatus===2)toolbar.append(button("确认结单并评价",()=>{
      const form=h("form",{className:"form"},field("处理满意度","satisfied",{options:[["true","满意"],["false","不满意"]]}),field("评分","rating",{options:[[5,"5 分"],[4,"4 分"],[3,"3 分"],[2,"2 分"],[1,"1 分"]]}),field("评价内容","feedbackContent",{textarea:true,maxLength:512}));
      const feedback=dialog("评价本次服务",form);
      submit(form,"确认结单",async()=>{
        requireTrue(await ctx.api.send("POST","/ticket/feedback",{ticketId,satisfied:value(form,"satisfied")==="true",rating:choice(value(form,"rating"),[1,2,3,4,5],"评分"),feedbackContent:textField(value(form,"feedbackContent"),"评价内容",512,false,true)||null}));
        feedback.close();await done("工单已结单，感谢反馈");
      });
    },"primary"));
  }
  if(open&&(staff||owner)&&t.priority<3)toolbar.append(button("升级优先级",()=>{
    const options=t.priority===2?[[3,"特急"]]:[[2,"紧急"],[3,"特急"]];
    const form=h("form",{className:"form"},field("目标优先级","targetLevel",{options}),field("升级原因","reason",{textarea:true,required:true,maxLength:128}));
    const escalate=dialog("升级优先级",form);
    submit(form,"提交升级",async()=>{
      requireTrue(await ctx.api.send("POST",staff?"/ticket/admin/escalate":"/ticket/my/escalate",{ticketId,targetLevel:choice(value(form,"targetLevel"),[2,3],"优先级"),reason:textField(value(form,"reason"),"升级原因",128,true,true)}));
      escalate.close();await done("优先级已更新",true);
    });
  }));
  if(toolbar.childElementCount)body.append(h("div",{className:"divider"}),toolbar);
}

/** 创建工单保留原提交身份，只有安全类问题开放高优先级。 */
function ticketEditor(ctx,onSuccess){
  if(ctx.session.actions().ticket)throw new Error("请先核对上一次工单提交");
  const form=h("form",{className:"form"},
    h("div",{className:"form-grid"},field("问题类型","ticketType",{options:Object.entries(TICKET_TYPES)}),field("优先级","priority",{options:[[1,"普通"]]})),
    field("关联订单号（可选）","orderId",{maxLength:19,inputMode:"numeric",placeholder:"订单详情中的订单号"}),
    field("工单标题","title",{required:true,maxLength:128,placeholder:"简要描述需要帮助的问题"}),
    field("问题描述","content",{textarea:true,required:true,maxLength:1536,placeholder:"描述发生时间、相关行程和希望如何处理"}));
  const priorityInput=form.elements.namedItem("priority");
  form.elements.namedItem("ticketType").addEventListener("change",()=>{
    const options=value(form,"ticketType")==="4"?[[1,"普通"],[2,"紧急"],[3,"特急"]]:[[1,"普通"]];
    priorityInput.replaceChildren(...options.map(([val,label])=>h("option",{value:val},label)));
  });
  const d=dialog("提交客服工单",form);
  submit(form,"提交工单",async()=>{
    const body=ticketBody({userType:ctx.profile.role==="DRIVER"?2:1,...Object.fromEntries(["orderId","ticketType","priority","title","content"].map(k=>[k,value(form,k)]))});
    try{
      const id=await createOnce(ctx,"ticket",body);d.close();toast("工单已提交");await onSuccess(id);
    }catch(error){
      if(ctx.session.actions().ticket){d.close();await onSuccess(null);toast(error.message,"error");return;}
      throw error;
    }
  });
}
/** 用户与后台共用列表表现，分别调用本人或后台分页接口。 */
export function ticketsView(ctx){
  const staff=["ADMIN","SUPPORT"].includes(ctx.profile.role);
  let current=1,status="",type="",keyword="",scope="all";
  const filters=h("form",{className:"filter-row"},field("状态","status",{options:[["","全部状态"],...Object.entries(TICKET_STATUS)]}),field("类型","type",{options:[["","全部类型"],...Object.entries(TICKET_TYPES)]}),field("关键词","keyword",{maxLength:128,placeholder:"搜索工单标题或内容"}));
  if(staff)filters.append(field("处理范围","scope",{options:[["all","全部工单"],["mine","我负责的工单"]]}));
  const r=resource(ctx,async()=>pageData(await ctx.api.send("POST",staff?"/ticket/admin/page":"/ticket/my/page",{current,size:20,status:status===""?null:Number(status),type:type===""?null:Number(type),keyword:keyword||null,handlerId:scope==="mine"?ctx.profile.userId:null})),(data,refresh)=>h("div",{},data.records.length?table(ticketColumns(ctx,refresh),data.records,t=>t.ticketId):empty("暂无工单",staff?"当前筛选条件下没有工单。":"有行程或服务问题时，可提交工单联系人工客服。"),pagination(data,next=>{current=next;refresh();})));
  filters.append(h("button",{type:"submit",className:"button secondary"},"筛选"));
  filters.addEventListener("submit",safe(async event=>{event.preventDefault();keyword=textField(value(filters,"keyword"),"关键词",128,false);status=value(filters,"status");type=value(filters,"type");scope=staff?value(filters,"scope"):"all";current=1;await r.refresh();}));
  const pending=h("div");
  const success=async id=>{renderPending();await r.refresh();if(id)await ticketDetail(ctx,id,r.refresh);};
  const renderPending=()=>pending.replaceChildren(pendingCreation(ctx,"ticket",body=>h("p",{className:"body-text"},body.title+" · "+TICKET_TYPES[body.ticketType]),success)||h("span"));
  if(!staff)renderPending();
  return h("div",{},heading(staff?"客服工单":"我的工单",staff?"认领、分配与处理用户问题，沟通记录随工单保存。":"提交问题、补充信息，并查看客服的处理进展。",[!staff&&button("提交工单",safe(()=>ticketEditor(ctx,success)),"primary"),button("刷新",safe(r.refresh))]),pending,card("",h("div",{},filters,r.host)));
}
