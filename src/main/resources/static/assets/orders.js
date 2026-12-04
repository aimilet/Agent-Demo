/** 订单工作区：真实分页、详情、费用预估与稳定创建，支付明确标为模拟，取消由后端核算费用。 */
import {h,heading,card,field,value,submit,button,dialog,empty,table,pagination,keyValue,note,toast} from "./dom.js";
import {ORDER_STATUS,VEHICLES,longId,money,dateText,newId,textField} from "./protocol.js";
import {routes} from "./api.js";
import {resource,safe,pageData,requireTrue,orderBadge,routeSummary} from "./ui.js";
import {orderBody,createOnce,pendingCreation} from "./creation.js";

export function orderColumns(ctx,refresh){
  return [
    {label:"订单 / 路线",render:o=>h("div",{},routeSummary(o),h("div",{className:"id-text"},o.orderId))},
    {label:"车型",render:o=>VEHICLES[o.vehicleType]||"—"},
    {label:"状态",render:o=>orderBadge(o.orderStatus)},
    {label:"金额",render:o=>h("strong",{},money(o.realPrice??o.estPrice))},
    {label:"创建时间",render:o=>dateText(o.createTime)},
    {label:"操作",render:o=>button("查看详情",safe(()=>orderDetail(ctx,o.orderId,refresh)),"text")},
  ];
}
/** 详情再次读取权威状态，按钮还要受真实角色和订单归属限制。 */
export async function orderDetail(ctx,id,refresh=async()=>{}){
  const order=await ctx.api.send("GET",routes.order(id));
  if(!order)throw new Error("订单不存在");
  const body=h("div",{},h("div",{className:"row between"},orderBadge(order.orderStatus),h("strong",{className:"amount"},money(order.realPrice??order.estPrice))),
    routeSummary(order),h("div",{className:"divider"}),
    keyValue([["订单号",order.orderId],["车型",VEHICLES[order.vehicleType]],["乘客",order.userId],["司机",order.driverId||"等待接单"],["创建时间",dateText(order.createTime)],["预约时间",dateText(order.scheduledTime)],["预计里程",order.estDistance==null?"—":String(order.estDistance)+" km"],["实际里程",order.realDistance==null?"—":String(order.realDistance)+" km"],["安全码",order.safetyCode||"—"],["完成时间",dateText(order.finishTime)],["基础费",money(order.priceBase)],["时长费",money(order.priceTime)],["里程与远途费",money(order.priceDistance)],["加急费",money(order.priceExpedited)]]),
    order.cancelReason&&note("取消原因："+order.cancelReason));
  body.className="order-detail";
  const d=dialog("订单详情",body,"large");
  const toolbar=h("div",{className:"toolbar detail-actions"});
  const owner=String(order.userId)===String(ctx.profile.userId),driver=String(order.driverId)===String(ctx.profile.userId);
  if(owner&&order.orderStatus===50){
    toolbar.append(button("模拟支付",()=>{
      const form=h("form",{className:"form"},note("此入口仅模拟订单支付状态，不会发起真实扣款。","warning"),
        field("模拟支付渠道","payChannel",{options:[[1,"微信"],[2,"支付宝"],[3,"银行卡"]]}));
      const payment=dialog("模拟支付 · "+money(order.realPrice),form);
      submit(form,"确认模拟支付",async()=>{
        requireTrue(await ctx.api.send("POST",routes.order(order.orderId)+"/pay",{payChannel:Number(value(form,"payChannel")),tradeNo:newId("demo")}));
        payment.close();d.close();toast("订单模拟支付已完成");await refresh();
      });
    },"primary"));
  }
  const cancellable=ctx.profile.role==="ADMIN"?[10,20,30,40].includes(order.orderStatus):owner?[10,20,30].includes(order.orderStatus):ctx.profile.role==="DRIVER"&&driver?[20,30,40].includes(order.orderStatus):false;
  if(cancellable)toolbar.append(button("取消订单",()=>{
    const form=h("form",{className:"form"},note("订单取消费用由服务端按当前状态核算，取消后会显示实际费用。","warning"),field("取消原因","cancelReason",{required:true,maxLength:255}));
    const cancel=dialog("确认取消订单",form);
    submit(form,"确认取消",async()=>{
      const fee=await ctx.api.send("POST",routes.order(order.orderId)+"/cancel",{cancelReason:textField(value(form,"cancelReason"),"取消原因",255)});
      if(typeof fee!=="string"||!Number.isFinite(Number(fee)))throw new Error("取消结果尚未确认，请刷新订单");
      cancel.close();d.close();toast("订单已取消，取消费 "+money(fee));await refresh();
    }).className="button danger";
  },"danger"));
  if(toolbar.childElementCount)body.append(h("div",{className:"divider"}),toolbar);
}

/** 下单表单支持常用地点；预估对应当前输入，修改路线或偏好后必须重新预估。 */
function orderEditor(ctx,onSuccess){
  if(ctx.session.actions().order)throw new Error("请先核对上一次订单提交");
  const form=h("form",{className:"form"});
  for(const [prefix,label] of [["start","出发地"],["end","目的地"]]){
    form.append(field(label,prefix+"Address",{required:true,maxLength:255,placeholder:"填写详细地址"}),h("div",{className:"form-grid"},field(label+"经度",prefix+"Lng",{required:true,inputMode:"decimal",placeholder:"高德地图经度"}),field(label+"纬度",prefix+"Lat",{required:true,inputMode:"decimal",placeholder:"高德地图纬度"})));
  }
  form.append(h("div",{className:"form-grid"},field("车型","vehicleType",{options:Object.entries(VEHICLES)}),field("加急","isExpedited",{options:[[0,"普通出行"],[1,"加急出行"]]})),
    h("div",{className:"form-grid"},field("出发方式","isReservation",{options:[[0,"现在出发"],[1,"预约出发"]]}),field("预约时间","scheduledTime",{type:"datetime-local",disabled:true})));
  const quote=h("div"),summary=()=>orderBody(Object.fromEntries(["startAddress","startLat","startLng","endAddress","endLat","endLng","vehicleType","isReservation","isExpedited","scheduledTime"].map(k=>[k,value(form,k)])));
  let estimateBody="",quoteSerial=0;
  const invalidate=()=>{quoteSerial++;estimateBody="";quote.replaceChildren();};
  form.addEventListener("input",invalidate);
  form.elements.namedItem("isReservation").addEventListener("change",()=>{
    const input=form.elements.namedItem("scheduledTime"),reservation=value(form,"isReservation")==="1";
    input.disabled=!reservation;input.required=reservation;invalidate();
  });
  const estimate=button("预估费用",safe(async()=>{
    if(!form.reportValidity())return;
    const body=summary(),snapshot=JSON.stringify(body),serial=++quoteSerial;
    estimate.disabled=true;
    try{
      const result=await ctx.api.send("POST","/order/estimate",{startLat:body.startLat,startLng:body.startLng,endLat:body.endLat,endLng:body.endLng,vehicleType:body.vehicleType,isExpedited:body.isExpedited});
      if(!form.isConnected||serial!==quoteSerial||snapshot!==JSON.stringify(summary()))return;
      if(!result||result.estPrice==null||!Number.isFinite(Number(result.estPrice)))throw new Error("服务尚未给出费用预估");
      estimateBody=snapshot;
      quote.replaceChildren(card("预估费用",h("div",{},h("strong",{className:"amount"},money(result.estPrice)),h("p",{className:"subtitle"},"以实际行程费用为准。"),keyValue([["基础费用",money(result.estPriceBase)],["时长费用",money(result.estPriceTime)],["远途费用",money(result.estPriceDistance)],["加急费用",money(result.estPriceExpedited)]]))));
    }finally{estimate.disabled=false;}
  }),"secondary");
  form.append(h("p",{className:"field-hint"},"也可以在出行助理中直接描述路线，由助理补全地址。"),estimate,quote);
  const d=dialog("创建出行订单",form,"large");
  submit(form,"确认并创建订单",async()=>{
    const body=summary();
    if(estimateBody!==JSON.stringify(body))throw new Error("请先预估当前路线的费用");
    try{
      const id=await createOnce(ctx,"order",body);d.close();toast("订单已创建");await onSuccess(id);
    }catch(error){
      if(ctx.session.actions().order){d.close();await onSuccess(null);toast(error.message,"error");return;}
      throw error;
    }
  });
  const places=h("div");
  form.prepend(places);
  ctx.api.send("GET","/user/poi").then(list=>{
    if(!form.isConnected||!Array.isArray(list)||!list.length)return;
    for(const [prefix,label] of [["start","出发地"],["end","目的地"]]){
      const pick=field("从常用地点选择"+label,prefix+"Poi",{options:[["","手动填写"],...list.map((p,i)=>[String(i),p.poiTag+" · "+p.poiName])]});
      pick.querySelector("select").addEventListener("change",event=>{
        if(event.target.value==="")return;
        const p=list[Number(event.target.value)];
        form.elements.namedItem(prefix+"Address").value=p.poiAddress||p.poiName;
        form.elements.namedItem(prefix+"Lng").value=p.longitude??"";
        form.elements.namedItem(prefix+"Lat").value=p.latitude??"";invalidate();
      });
      places.append(pick);
    }
  }).catch(error=>{if(error.name!=="AbortError"&&form.isConnected)places.replaceChildren(note("常用地点未能读取："+error.message,"error"));});
}
/** 按真实角色读取订单范围，用户创建与未知提交核对共享同一稳定入口。 */
export function ordersView(ctx){
  let page=1,status="";
  const filters=h("div",{className:"filter-row"},field("订单状态","status",{options:[["","全部状态"],...Object.entries(ORDER_STATUS)]}));
  const r=resource(ctx,async()=>pageData(await ctx.api.send("POST","/order/page",{page,size:20,statusList:status===""?null:[Number(status)]})),(data,refresh)=>h("div",{},data.records.length?table(orderColumns(ctx,refresh),data.records,o=>o.orderId):empty("暂无订单","完成下单后，行程信息会显示在这里。"),pagination(data,next=>{page=next;refresh();})));
  filters.querySelector("select").addEventListener("change",event=>{status=event.target.value;page=1;r.refresh();});
  const host=h("div");
  const success=async id=>{renderPending();await r.refresh();if(id)await orderDetail(ctx,id,r.refresh);};
  const pending=h("div");
  const renderPending=()=>pending.replaceChildren(pendingCreation(ctx,"order",routeSummary,success)||h("span"));
  renderPending();
  host.append(heading(ctx.profile.role==="USER"||ctx.profile.role==="DRIVER"?"我的订单":ctx.profile.role==="ADMIN"?"订单管理":"订单查询","查看行程、费用与最新订单状态。",[ctx.profile.role==="USER"&&button("创建订单",safe(()=>orderEditor(ctx,success)),"primary"),button("刷新",safe(r.refresh))]),pending,card("",h("div",{},filters,r.host)));
  return host;
}
