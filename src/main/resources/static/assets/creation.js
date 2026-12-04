/** 创建边界：规范化订单/工单参数，以标签页保存的稳定键核对未知结果；各业务视图与测试共用。 */
import {ApiError} from "./api.js";
import {textField,coordinate,longId,opaqueId,localDateTime} from "./protocol.js";
import {h,card,note,button,confirmAction,toast} from "./dom.js";

export function choice(value,allowed,label){
  if(!["number","string"].includes(typeof value)||!String(value).match(/^\d+$/))throw new Error(label+"不正确");
  const n=Number(value);
  if(!allowed.includes(n))throw new Error(label+"不正确");
  return n;
}
/** 直接订单不接受用户身份、价格或工具内部字段，预约时间按后端本地时间协议提交。 */
export function orderBody(input){
  const isReservation=choice(input.isReservation,[0,1],"预约类型");
  let scheduledTime=null;
  if(isReservation){
    const raw=String(input.scheduledTime||"").replace(" ","T");
    scheduledTime=localDateTime(raw);
    if(!scheduledTime)throw new Error("请选择预约时间");
  }
  return {startAddress:textField(input.startAddress,"起点地址",255),startLat:coordinate(input.startLat,true),startLng:coordinate(input.startLng),
    endAddress:textField(input.endAddress,"终点地址",255),endLat:coordinate(input.endLat,true),endLng:coordinate(input.endLng),
    vehicleType:choice(input.vehicleType,[1,2,3],"车型"),isReservation,isExpedited:choice(input.isExpedited,[0,1],"加急设置"),scheduledTime};
}
export function ticketBody(input){
  const ticketType=choice(input.ticketType,[1,2,3,4,5],"工单类型"),priority=choice(input.priority,[1,2,3],"优先级");
  if(priority>1&&ticketType!==4)throw new Error("只有安全问题允许在创建时使用高优先级");
  return {userType:choice(input.userType,[1,2],"发起人类型"),orderId:input.orderId?longId(input.orderId,"关联订单号"):null,ticketType,priority,
    title:textField(input.title,"工单标题",128),content:textField(input.content,"问题描述",1536,true,true)};
}

/** 创建只发一次。连接中断或 5xx 保留原键；明确参数拒绝才解除待核对状态。 */
export async function createOnce(ctx,kind,body){
  const normal=(kind==="order"?orderBody:ticketBody)(body),action=ctx.session.creation(kind,normal);
  try{
    const result=await ctx.api.send("POST",kind==="order"?"/order":"/ticket/submit",action.body,{headers:{"Idempotency-Key":action.key}});
    const id=kind==="order"?longId(result,"订单号"):opaqueId(result,"工单号",16);
    ctx.session.complete(kind);return id;
  }catch(error){
    if(error instanceof ApiError&&!error.unknown&&[400,403,404,422].includes(error.code))ctx.session.complete(kind);
    throw error;
  }
}
/** 未知结果提供明确的原提交核对入口，用户修改内容前先解决上一笔创建。 */
export function pendingCreation(ctx,kind,summary,onSuccess){
  const action=ctx.session.actions()[kind];
  if(!action)return null;
  const host=h("div");
  try{
    if(action.kind!==kind||typeof action.key!=="string"||!/^[A-Za-z0-9_-]{1,64}$/.test(action.key))throw new Error("原提交标识格式不正确");
    const body=(kind==="order"?orderBody:ticketBody)(action.body);
    host.append(card("上一次提交待核对",h("div",{},note("这笔提交的结果尚未确认。继续核对会使用原内容，避免重复创建。","warning"),summary(body),button("继续核对原提交",()=>confirmAction("继续核对","将使用上一次的原始内容核对创建结果。",async()=>{
      const id=await createOnce(ctx,kind,body);toast("原提交已确认");host.remove();await onSuccess(id);
    }),"primary"))));
  }catch(error){host.append(note(error.message+"，请先查看已有业务记录。","error"));}
  return host;
}
