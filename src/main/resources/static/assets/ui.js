/** 页面数据装载与公共业务表现：各视图共享加载代次、状态、详情和错误出口，避免旧请求覆盖新筛选。 */
import {h,loading,note,toast,badge} from "./dom.js";
import {ORDER_STATUS,TICKET_STATUS,dateText,money} from "./protocol.js";

export function orderBadge(code){return badge(ORDER_STATUS[code] || "未知状态",code===60?"success":code===90?"neutral":code===50?"warning":code===40?"primary":"info");}
export function ticketBadge(code){return badge(TICKET_STATUS[code] || "未知状态",code===3?"success":code===4?"neutral":code===2?"warning":"info");}
export function routeSummary(order){
  return h("div",{className:"route-summary"},h("span",{className:"route-origin"},order.startAddress || "起点待核对"),h("span",{className:"route-destination"},order.endAddress || "终点待核对"));
}
export function orderSubtitle(order){return h("small",{className:"muted"},dateText(order.scheduledTime || order.createTime)+" · "+money(order.realPrice ?? order.estPrice));}

/** 只对仍在页面、且代次相同的结果更新 DOM；业务错误不变成空列表。 */
export function resource(ctx,loader,render) {
  const host=h("div"),generation=ctx.api.generation;
  let serial=0;
  const refresh=async()=>{
    const mine=++serial;host.replaceChildren(loading());
    try{
      const data=await loader();
      if(mine===serial && generation===ctx.api.generation && host.isConnected)host.replaceChildren(render(data,refresh));
    }catch(error){
      if(error.name!=="AbortError" && mine===serial && host.isConnected)host.replaceChildren(note(error.message || "读取失败","error"));
    }
  };
  queueMicrotask(refresh);
  return {host,refresh};
}
export function safe(action) {
  return async event=>{
    try{await action(event);}
    catch(error){if(error.name!=="AbortError")toast(error.message || "操作未完成","error");}
  };
}
export function requireTrue(data) {if(data!==true)throw new Error("操作尚未确认，请刷新后核对");return data;}
export function pageData(data){
  if(!data || !Array.isArray(data.records) || !/^\d+$/.test(String(data.total)))throw new Error("列表响应格式不正确");
  return data;
}
