/** 状态与 HTTP 回归：验证创建重试、身份隔离、原请求重连和独立明确确认，不连接真实业务服务。 */
import test from "node:test";
import assert from "node:assert/strict";
import {webcrypto} from "node:crypto";
import {Session} from "../../src/main/resources/static/assets/session.js";
import {Api,ApiError} from "../../src/main/resources/static/assets/api.js";
import {createOnce,orderBody} from "../../src/main/resources/static/assets/creation.js";
import {ChatState} from "../../src/main/resources/static/assets/chat-state.js";
import {DriverPresence} from "../../src/main/resources/static/assets/driver.js";

globalThis.crypto ||= webcrypto;
class Storage {
  constructor(){this.data=new Map();}
  getItem(key){return this.data.get(key)||null;}
  setItem(key,value){this.data.set(key,value);}
  removeItem(key){this.data.delete(key);}
}
const newSession=()=>{const s=new Session(new Storage());s.bind("1");return s;};
const order={startAddress:"北门",startLat:39.8,startLng:116.3,endAddress:"南站",endLat:39.9,endLng:116.4,vehicleType:1,isReservation:0,isExpedited:0,scheduledTime:null};
const task={taskId:"order_001",intent:"ORDER",status:"WAITING_CONFIRMATION",version:1,confirmationId:"quote_001",facts:{}};
const quote={VEHICLE_TYPE:"1",IS_RESERVATION:"0",IS_EXPEDITED:"0",START_ADDRESS:"北门",START_LAT:"39.8",START_LNG:"116.3",END_ADDRESS:"南站",END_LAT:"39.9",END_LNG:"116.4",EST_PRICE:"25"};
const emit=(send,type,payload)=>send({type,payload});
function context(tasks=[]){
  const ctx={session:newSession(),profile:{userId:"1",role:"USER"},api:{generation:0}};
  ctx.api.send=async(method,path)=>{
    if(path==="/chat/v2/newuuid")return "chat_001";
    if(path.startsWith("/chat/v2/tasks/"))return tasks;
    if(path==="/chat/v2/restore")return false;
    return null;
  };
  return ctx;
}
function completed(send,id,text="已回复",status="COMPLETED"){
  emit(send,"request",{requestId:id,status:"RUNNING"});emit(send,"message",text);emit(send,"request",{requestId:id,status});emit(send,"cursor",{requestId:id,after:3});
}

test("未知订单创建保留原键与原正文，显式核对只产生一个业务编号",async()=>{
  const session=newSession(),calls=[];
  const ctx={session,api:{send:async(method,path,body,options)=>{
    calls.push({method,path,body:structuredClone(body),key:options.headers["Idempotency-Key"]});
    if(calls.length===1)throw new ApiError("连接中断",0,true);
    return "9223372036854775807";
  }}};
  await assert.rejects(createOnce(ctx,"order",order));
  assert.ok(session.actions().order);
  await assert.rejects(createOnce(ctx,"order",{...order,endAddress:"其他终点"}),/先继续原提交/);
  assert.equal(calls.length,1);
  assert.equal(await createOnce(ctx,"order",order),"9223372036854775807");
  assert.deepEqual(calls[0],calls[1]);assert.equal(session.actions().order,undefined);
});
test("明确的参数拒绝解除待核对，5xx 保留稳定提交",async()=>{
  const session=newSession(),ctx={session,api:{send:async()=>{throw new ApiError("参数错误",400,false);}}};
  await assert.rejects(createOnce(ctx,"order",order));assert.equal(session.actions().order,undefined);
  ctx.api.send=async()=>{throw new ApiError("暂时不可用",503,true);};
  await assert.rejects(createOnce(ctx,"order",order));assert.ok(session.actions().order);
});
test("会话引用和幂等键按真实用户隔离，存储失败仍保留此页原键",()=>{
  const s=newSession(),a=s.creation("order",orderBody(order));s.saveChats([{id:"a"}]);
  s.bind("2");assert.equal(s.actions().order,undefined);assert.deepEqual(s.chats(),[]);
  const b=s.creation("order",orderBody(order));assert.notEqual(a.key,b.key);
  s.bind("1");assert.equal(s.actions().order.key,a.key);
  const warnings=[],broken=new Session({getItem:()=>null,setItem:()=>{throw new Error("quota");}},m=>warnings.push(m));broken.bind("3");
  const original=broken.creation("order",order);assert.equal(broken.creation("order",order).key,original.key);assert.ok(warnings.length);
  assert.throws(()=>broken.creation("__proto__",{}));
});
test("登录令牌不接受伪造角色和不合法身份",()=>{
  const s=newSession();
  assert.throws(()=>s.setAuth({token:"abc",role:"SUPERUSER",userId:"1",expiresInSec:100}));
  assert.throws(()=>s.setAuth({token:"abc\nheader",role:"ADMIN",userId:"1",expiresInSec:100}));
  const data=s.setAuth({token:"test-token",role:"USER",userId:"9223372036854775807",expiresInSec:100});
  assert.equal(s.auth().userId,data.userId);s.clearAuth();assert.equal(s.auth(),null);
});
test("HTTP 200 的业务失败不当作成功，Long 响应不丢精度",async t=>{
  const previous=globalThis.fetch;t.after(()=>globalThis.fetch=previous);
  globalThis.fetch=async()=>new Response('{"code":500,"message":"internal","data":null}',{status:200,headers:{"Content-Type":"application/json"}});
  const api=new Api();await assert.rejects(api.send("POST","/order",{}),e=>e instanceof ApiError&&e.unknown===true&&e.code===500);
  globalThis.fetch=async()=>new Response('{"code":0,"message":"legacy","data":true}',{status:200});
  await assert.rejects(api.send("GET","/user/current"));
  globalThis.fetch=async()=>new Response('{"code":200,"data":9223372036854775807}',{status:200});
  assert.equal(await api.send("GET","/order/1"),"9223372036854775807");
});
test("请求前已取消的 signal 生效，切换身份拒绝旧响应",async t=>{
  const previous=globalThis.fetch;t.after(()=>globalThis.fetch=previous);
  globalThis.fetch=async(_url,options)=>{if(options.signal.aborted)throw new DOMException("cancel","AbortError");return new Response('{"code":200,"data":true}');};
  const api=new Api(),controller=new AbortController();controller.abort();
  await assert.rejects(api.send("GET","/user/current",undefined,{signal:controller.signal}),{name:"AbortError"});
  let release,reading;
  const started=new Promise(resolve=>reading=resolve);
  globalThis.fetch=async()=>({ok:true,status:200,text:()=>{reading();return new Promise(resolve=>release=resolve);}});
  api.identity("first-user");
  const pending=api.send("GET","/user/current");await started;
  api.identity("second-user");release('{"code":200,"data":{"userId":"1"}}');
  await assert.rejects(pending,{name:"AbortError"});assert.equal(api.controllers.size,0);
});
test("API 流读取终态之后的 task 与 cursor，不提前结束",async t=>{
  const previous=globalThis.fetch;t.after(()=>globalThis.fetch=previous);
  const events=[{type:"request",payload:{requestId:"r",status:"COMPLETED"}},{type:"task",payload:{...task,status:"COMPLETED"}},{type:"cursor",payload:{requestId:"r",after:3}}];
  globalThis.fetch=async()=>new Response(new ReadableStream({start(controller){for(const event of events)controller.enqueue(new TextEncoder().encode("data:"+JSON.stringify(event)+"\n\n"));controller.close();}}),{headers:{"Content-Type":"text/event-stream"}});
  const received=[];await new Api().stream("GET","/chat/v2/requests/r",undefined,e=>received.push(e));
  assert.deepEqual(received,events);
});
test("断线自动 GET 原请求的服务端游标，丢弃未提交文字",async()=>{
  const ctx=context(),calls=[];
  ctx.api.stream=async(method,path,body,send)=>{
    calls.push({method,path,body});
    if(method==="POST"){
      emit(send,"request",{requestId:body.requestId,status:"RUNNING"});emit(send,"message","第一段");emit(send,"cursor",{requestId:body.requestId,after:2});
      emit(send,"message","应丢弃");throw new Error("network");
    }
    const id=calls[0].body.requestId;
    assert.ok(path.endsWith("?after=2"));emit(send,"message","第二段");emit(send,"request",{requestId:id,status:"COMPLETED"});emit(send,"cursor",{requestId:id,after:4});
  };
  const model=new ChatState(ctx);await model.send("天气怎样");
  assert.deepEqual(calls.map(c=>c.method),["POST","GET"]);
  assert.equal(model.journal(model.active.requests[0]).committed.text,"第一段第二段");
});
test("普通“好的”和天气消息不携带报价授权",async()=>{
  const ctx=context([task]),calls=[];
  ctx.api.stream=async(method,path,body,send)=>{calls.push({method,path,body});completed(send,body.requestId);};
  const model=new ChatState(ctx);
  await model.send("好的",{taskId:task.taskId});await model.send("那里天气怎样",{taskId:task.taskId,intentHint:"WEATHER"});
  assert.equal(calls[0].body.confirmationId,undefined);assert.equal(calls[1].body.confirmationId,undefined);
  assert.ok(calls.every(c=>c.path.includes("/c/")));
});
test("确认使用新请求 ID、原任务及最新报价，完成后旧卡片失效",async()=>{
  const latest=[task],ctx=context(latest),calls=[];
  ctx.api.stream=async(method,path,body,send)=>{
    calls.push({method,path,body});
    emit(send,"request",{requestId:body.requestId,status:"RUNNING"});
    if(path.includes("/c/")){
      emit(send,"task",task);emit(send,"confirm",JSON.stringify(quote));emit(send,"request",{requestId:body.requestId,status:"WAITING_CONFIRMATION"});
    }else{
      latest[0]={taskId:task.taskId,intent:"ORDER",version:1,status:"COMPLETED",orderId:"9223372036854775807",facts:{}};
      emit(send,"message","订单已创建");emit(send,"request",{requestId:body.requestId,status:"COMPLETED"});emit(send,"task",latest[0]);
    }
    emit(send,"cursor",{requestId:body.requestId,after:4});
  };
  const model=new ChatState(ctx);await model.send("去南站");
  const request=model.active.requests[0],q=model.journal(request).committed.quotes[0];
  assert.equal(model.confirmable(request,q),true);await model.feedback(request,q,"确认这单");
  assert.notEqual(calls[0].body.requestId,calls[1].body.requestId);
  assert.equal(calls[1].body.taskId,task.taskId);assert.equal(calls[1].body.confirmationId,task.confirmationId);assert.equal(calls[1].body.prompt,"确认这单");assert.ok(calls[1].path.includes("/r/"));
  assert.equal(model.confirmable(request,q),false);
});
test("恢复待确认会话只读重建原报价，完整 cursor 后才能确认",async()=>{
  const query={taskId:"query_001",intent:"ORDER_QUERY",status:"COMPLETED",version:0,referenceTaskId:task.taskId,facts:{}},latest=[{...task,facts:quote},query],ctx=context(latest),calls=[];
  ctx.api.send=async(method,path)=>{
    calls.push({method,path});
    if(path==="/chat/v2/restore")return method==="POST"?{chatId:"restored_001",messages:[{role:"ASSISTANT",content:"请核对行程"}],tasks:[latest[0]]}:true;
    if(path.startsWith("/chat/v2/tasks/"))return latest;
    throw new Error("不应调用其他业务接口");
  };
  let beforeCursor=false;
  const model=new ChatState(ctx);
  ctx.api.stream=async(method,path,body,send)=>{
    calls.push({method,path,body});
    emit(send,"request",{requestId:body.requestId,status:"RUNNING"});emit(send,"task",query);emit(send,"task",latest[0]);emit(send,"confirm",JSON.stringify(quote));
    beforeCursor=model.confirmable(model.active.requests[0],model.journal(model.active.requests[0]).staged.quotes[0]);
    emit(send,"message","当前草稿尚未创建订单");emit(send,"request",{requestId:body.requestId,status:"COMPLETED"});emit(send,"task",query);emit(send,"cursor",{requestId:body.requestId,after:7});
  };
  await model.restore();
  const view=calls.find(c=>c.body),current=model.quoteFor(task.taskId);
  assert.equal(view.method,"POST");assert.equal(view.path,"/chat/v2/c/restored_001");assert.equal(view.body.prompt,"查看当前下单草稿");
  assert.equal(view.body.taskId,task.taskId);assert.equal(view.body.confirmationId,undefined);assert.equal(view.body.intentHint,"ORDER_QUERY");
  assert.equal(beforeCursor,false);assert.equal(current.quote.confirmationId,task.confirmationId);assert.equal(current.quote.version,task.version);
  assert.equal(model.confirmable(current.request,current.quote),true);assert.equal(model.busy,false);
});
test("恢复待补充或待核对草稿不重放订单，也不从 facts 拼造确认",async()=>{
  for(const status of ["ACTIVE","QUARANTINED"]){
    const saved={taskId:"unfinished_001",intent:"ORDER",status,version:0,facts:{START_ADDRESS:"北门"}},ctx=context();
    ctx.api.send=async(method,path)=>{
      assert.equal(method,"POST");assert.equal(path,"/chat/v2/restore");
      return {chatId:"unfinished_chat",messages:[],tasks:[saved]};
    };
    ctx.api.stream=async()=>assert.fail("恢复未报价任务不应提交消息或重放写操作");
    const model=new ChatState(ctx);await model.restore();
    assert.equal(model.draft().status,status);assert.equal(model.quoteFor(saved.taskId),null);assert.equal(model.tasksReady,true);
    if(status==="QUARANTINED"){
      assert.ok(model.notice.includes("待核对"));await assert.rejects(model.viewDraft(saved.taskId),/该草稿无法继续/);
    }
  }
});
test("显式核对原提交保留请求正文，从零重建避免重复回复",async()=>{
  const ctx=context(),calls=[];
  ctx.api.stream=async(method,path,body,send)=>{calls.push({method,path,body:structuredClone(body)});completed(send,body.requestId,"只出现一次");};
  const model=new ChatState(ctx);await model.send("核对订单");
  const request=model.active.requests[0];await model.retry(request,true);
  assert.deepEqual(calls[0].body,calls[1].body);assert.equal(model.journal(request).committed.text,"只出现一次");
});
test("离开页面后迟到的任务读取不覆盖新页面状态",async()=>{
  const ctx=context();let release;
  const model=new ChatState(ctx);model.active={id:"chat_001",requests:[{body:{requestId:"req"}}],messages:[]};
  ctx.api.send=async()=>new Promise(resolve=>release=resolve);
  const pending=model.loadTasks();model.detach();release([task]);await pending;
  assert.equal(model.tasks.size,0);assert.equal(model.tasksReady,false);
});
test("司机退出时停止心跳，迟到的位置上报不能重新上线",async()=>{
  let release;
  const ctx={api:{send:async()=>new Promise(resolve=>release=resolve)}};
  const presence=new DriverPresence(ctx),pending=presence.report({lng:116.3,lat:39.8});
  presence.dispose();release(true);await pending;
  assert.equal(presence.enabled,false);assert.equal(presence.timer,null);
});
