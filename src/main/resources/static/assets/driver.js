/** 司机工作台：位置心跳随登录上下文保留，接单与状态流转读取真实订单，结束行程必须提供实际轨迹。 */
import {h,heading,card,field,value,submit,button,dialog,confirmAction,empty,table,pagination,keyValue,note,toast,badge} from "./dom.js";
import {coordinate,longId,textField,localDateTime,money,dateText,VEHICLES} from "./protocol.js";
import {query} from "./api.js";
import {resource,safe,pageData,requireTrue,orderBadge,routeSummary} from "./ui.js";
import {orderColumns,orderDetail} from "./orders.js";

/** 坐标由司机明确输入；20 秒心跳不并发上报，身份退出立即停止本标签页观察。 */
export class DriverPresence {
  constructor(ctx){this.ctx=ctx;this.online=null;this.position=null;this.enabled=false;this.alive=true;this.timer=null;this.inFlight=false;this.error="";this.listeners=new Set();this.revision=0;}
  emit(){for(const listener of this.listeners)listener();}
  subscribe(fn){this.listeners.add(fn);return()=>this.listeners.delete(fn);}
  async refresh(){
    const revision=++this.revision;
    const data=await this.ctx.api.send("GET","/order/driver/location");
    if(!this.alive||revision!==this.revision)return;
    if(!data||typeof data.online!=="boolean")throw new Error("司机在线状态格式不正确");
    this.online=data.online;this.position=data.online?{lng:coordinate(data.lng),lat:coordinate(data.lat,true)}:null;
    this.enabled=data.online;this.error="";if(this.enabled)this.schedule();else clearTimeout(this.timer);this.emit();
    return data;
  }
  async report(position){
    if(this.inFlight)throw new Error("位置正在上报，请稍候");
    const body={lng:coordinate(position.lng),lat:coordinate(position.lat,true)};
    const revision=++this.revision;this.inFlight=true;clearTimeout(this.timer);this.emit();
    try{
      requireTrue(await this.ctx.api.send("POST","/order/driver/location",body));
      if(!this.alive||revision!==this.revision)return;
      this.position=body;this.online=true;this.enabled=true;this.error="";this.schedule();this.emit();
    }finally{this.inFlight=false;this.emit();}
  }
  schedule(){
    clearTimeout(this.timer);
    if(!this.enabled||!this.alive)return;
    this.timer=setTimeout(async()=>{
      if(!this.alive||!this.enabled||!this.position)return;
      if(this.inFlight){this.schedule();return;}
      try{await this.report(this.position);}
      catch(error){if(error.name!=="AbortError"&&this.alive){this.enabled=false;this.online=null;this.error="位置上报中断，请重新上线并核对位置。";this.emit();}}
    },20000);
  }
  async offline(){
    if(this.inFlight)throw new Error("位置正在上报，请稍候再下线");
    this.revision++;
    requireTrue(await this.ctx.api.send("POST","/order/driver/offline"));
    clearTimeout(this.timer);this.enabled=false;this.online=false;this.position=null;this.error="";this.emit();
  }
  dispose(){this.alive=false;clearTimeout(this.timer);this.listeners.clear();this.enabled=false;}
}
/** 实际轨迹只校验经纬度点，不用估算路线或虚构位置代替计费依据。 */
export function realPolyline(value){
  const raw=textField(value,"实际轨迹",100000),points=raw.split(";");
  if(points.length<2||points.length>2000)throw new Error("实际轨迹需要 2～2000 个坐标点");
  return points.map(point=>{
    const pair=point.trim().split(",");
    if(pair.length!==2)throw new Error("轨迹格式应为 经度,纬度;经度,纬度");
    coordinate(pair[0]);coordinate(pair[1],true);
    return pair.map(n=>n.trim()).join(",");
  }).join(";");
}
function finishForm(ctx,order,refresh){
  const form=h("form",{className:"form"},note("结束行程将按实际轨迹计算账单。请输入真实行驶轨迹，并核对实际终点。"),
    field("实际终点","endAddress",{required:true,maxLength:255,value:order.endAddress||""}),
    h("div",{className:"form-grid"},field("终点经度","endLng",{required:true,inputMode:"decimal",value:order.endLng??""}),field("终点纬度","endLat",{required:true,inputMode:"decimal",value:order.endLat??""})),
    field("实际到达时间（可选）","arriveTime",{type:"datetime-local",hint:"不填写时使用服务端当前时间。"}),
    field("实际行驶轨迹","realPolyline",{textarea:true,required:true,maxLength:100000,placeholder:"经度,纬度;经度,纬度;…",hint:"高德地图坐标。请使用实际轨迹记录，不要填入预估路线。"}));
  const d=dialog("结束行程并生成账单",form,"large");
  submit(form,"确认结束行程",async()=>{
    const bill=await ctx.api.send("POST","/order/driver/finish",{orderId:longId(order.orderId),endAddress:textField(value(form,"endAddress"),"实际终点",255),endLng:coordinate(value(form,"endLng")),endLat:coordinate(value(form,"endLat"),true),arriveTime:localDateTime(value(form,"arriveTime")),realPolyline:realPolyline(value(form,"realPolyline"))});
    if(!bill||longId(bill.orderId)!==longId(order.orderId)||bill.realPrice==null)throw new Error("结束结果尚未确认，请刷新订单核对");
    d.close();toast("行程已结束");await refresh();
    dialog("本次行程账单",h("div",{},h("strong",{className:"amount"},money(bill.realPrice)),keyValue([["订单号",bill.orderId],["基础费",money(bill.priceBase)],["时长费",money(bill.priceTime)],["里程与远途费",money(bill.priceDistance)],["加急费",money(bill.priceExpedited)]])));
  });
}
/** 司机工作台持有登录上下文中的位置服务，切换页面保留在线心跳。 */
export function driverView(ctx){
  ctx.presence ||= new DriverPresence(ctx);
  const presence=ctx.presence,status=h("div"),position=h("form",{className:"form"},
    h("div",{className:"form-grid"},field("当前经度","lng",{required:true,inputMode:"decimal",placeholder:"高德地图经度"}),field("当前纬度","lat",{required:true,inputMode:"decimal",placeholder:"高德地图纬度"})),
    h("p",{className:"field-hint"},"保持此标签页打开以维持在线状态。移动后请更新位置。"));
  submit(position,"上线 / 更新位置",async()=>{
    await presence.report({lng:value(position,"lng"),lat:value(position,"lat")});toast("位置已上报");await pool.refresh();
  });
  const renderPresence=()=>{
    status.replaceChildren(h("div",{className:"location-card"},h("div",{className:"location-title"},presence.online===true?"你已在线":presence.online===false?"当前离线":"在线状态待核对",h("small",{},presence.position?String(presence.position.lng)+"，"+String(presence.position.lat):"上线后可查询附近订单")),presence.online!==false&&button("下线",safe(async()=>{await presence.offline();toast("已下线");await pool.refresh();}),"secondary",{disabled:presence.inFlight})));
    if(presence.error)status.append(note(presence.error,"error"));
  };
  const unsubscribe=presence.subscribe(renderPresence);ctx.onLeave(unsubscribe);
  presence.refresh().then(()=>{if(!position.isConnected)return;if(presence.position){if(!value(position,"lng"))position.elements.namedItem("lng").value=presence.position.lng;if(!value(position,"lat"))position.elements.namedItem("lat").value=presence.position.lat;}renderPresence();pool.refresh();}).catch(error=>{if(error.name!=="AbortError"&&status.isConnected)status.replaceChildren(note(error.message,"error"));});
  renderPresence();
  const current=resource(ctx,()=>ctx.api.send("GET","/order/driver/current"),(order,refresh)=>{
    if(!order)return empty("当前没有正在服务的订单","上线后可以在附近订单中接单。");
    const actions=[button("订单详情",safe(()=>orderDetail(ctx,order.orderId,refresh)),"text")];
    if(order.orderStatus===20)actions.push(button("已到达上车点",()=>confirmAction("确认到达","确认已到达乘客上车点。",async()=>{requireTrue(await ctx.api.send("POST","/order/driver/arrive",{orderId:longId(order.orderId)}));toast("已记录到达");await refresh();}),"primary"));
    if(order.orderStatus===30)actions.push(button("乘客上车，开始行程",()=>confirmAction("开始行程","确认乘客已上车，开始计费。",async()=>{requireTrue(await ctx.api.send("POST","/order/driver/start",{orderId:longId(order.orderId)}));toast("行程已开始");await refresh();}),"primary"));
    if(order.orderStatus===40)actions.push(button("结束行程",()=>finishForm(ctx,order,async()=>{await Promise.all([refresh(),tasks.refresh(),pool.refresh()]);}),"primary"));
    return h("div",{className:"order-active"},h("div",{className:"row between"},orderBadge(order.orderStatus),h("strong",{className:"amount"},money(order.estPrice))),routeSummary(order),keyValue([["订单号",order.orderId],["车型",VEHICLES[order.vehicleType]],["预约时间",dateText(order.scheduledTime)],["安全码",order.safetyCode]]),h("div",{className:"toolbar detail-actions"},actions));
  });
  let page=1,finished=false;
  const pool=resource(ctx,async()=>{
    if(!presence.enabled)return null;
    return pageData(await ctx.api.send("GET","/order/driver/pool/page"+query({page,size:10})));
  },(data,refresh)=>{
    if(!data)return empty("上线后查看附近订单","填写当前位置并上线，服务端按司机位置查询订单。");
    return h("div",{},data.records.length?table([
      {label:"行程",render:o=>h("div",{},routeSummary(o),h("div",{className:"id-text"},o.orderId))},
      {label:"距你",render:o=>o.distanceKm==null?"—":String(o.distanceKm)+" km"},
      {label:"车型",render:o=>VEHICLES[o.vehicleType]},
      {label:"预估费用",render:o=>money(o.estPrice)},
      {label:"操作",render:o=>button("接单",()=>confirmAction("确认接单","接单后请前往“"+o.startAddress+"”接乘客。",async()=>{
        if(!presence.enabled||!presence.position)throw new Error("请先上线并核对位置");
        requireTrue(await ctx.api.send("POST","/order/driver/accept",{orderId:longId(o.orderId),currentLng:presence.position.lng,currentLat:presence.position.lat}));
        toast("接单成功");await Promise.all([refresh(),current.refresh(),tasks.refresh()]);
      }),"primary")},
    ],data.records,o=>o.orderId):empty("附近暂无可接订单","可更新当前位置后再次刷新。"),pagination(data,next=>{page=next;refresh();}));
  });
  const taskFilter=field("任务范围","finished",{options:[["false","待处理任务"],["true","今日已完成"]]});
  const tasks=resource(ctx,()=>ctx.api.send("GET","/order/driver/tasks"+query({isFinished:finished})),(list,refresh)=>{
    if(!Array.isArray(list))throw new Error("司机任务响应格式不正确");
    return list.length?table(orderColumns(ctx,refresh),list,o=>o.orderId):empty("暂无此类任务","订单接单或完成后会显示在这里。");
  });
  taskFilter.querySelector("select").addEventListener("change",e=>{finished=e.target.value==="true";tasks.refresh();});
  return h("div",{},heading("司机工作台","维护在线位置，接单并完成行程。",[button("刷新工作台",safe(async()=>{await presence.refresh();await Promise.all([current.refresh(),pool.refresh(),tasks.refresh()]);}))]),
    status,h("div",{className:"grid two"},card("在线位置",position),card("当前行程",current.host)),
    card("附近订单",pool.host,button("刷新附近订单",safe(pool.refresh),"text")),card("我的任务",h("div",{},taskFilter,tasks.host)));
}
