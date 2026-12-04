/** 页面连接回归：使用明确隔离的 DOM/HTTP 替身验证四角色导航与关键表单，不声称真实浏览器或后端联调。 */
import test from "node:test";
import assert from "node:assert/strict";
import {webcrypto} from "node:crypto";
import {installDom} from "./dom_fixture.mjs";

globalThis.crypto ||= webcrypto;
const nativeTimeout=globalThis.setTimeout;
globalThis.setTimeout=(fn,ms,...args)=>{const timer=nativeTimeout(fn,ms,...args);if(ms>1000)timer.unref();return timer;};
const roles={USER:"1",ADMIN:"2",SUPPORT:"3",DRIVER:"4"};
const orderId="9100000000000000501";
const order={orderId,userId:"1",driverId:null,vehicleType:1,isReservation:0,isExpedited:0,startAddress:"北京南站",startLat:39.86,startLng:116.38,endAddress:"中关村",endLat:39.98,endLng:116.3,orderStatus:50,estPrice:28.5,realPrice:32.8,createTime:"2026-11-04T09:30:00"};
const ticket={ticketId:"T260110400001",userId:"1",title:"费用问题",content:"核对费用",ticketType:2,ticketStatus:0,priority:1,handlerId:null,createdAt:"2026-11-04T09:30:00",chatHistory:[]};
const doc={documentId:"doc_001",title:"运营手册",fileName:"手册.md",status:"READY",sizeBytes:30,textChars:10,lineCount:3,chunkCount:1,updatedAt:"2026-11-04T09:30:00"};
const paged=records=>({page:1,size:20,total:records.length,records});
const quoteBody={VEHICLE_TYPE:"1",IS_RESERVATION:"0",IS_EXPEDITED:"0",START_ADDRESS:"北京南站",START_LAT:"39.86",START_LNG:"116.38",END_ADDRESS:"中关村",END_LAT:"39.98",END_LNG:"116.3",EST_PRICE:"28.5"};
function backend({restoreTask=null}={}){
  const calls=[],users=Object.entries(roles).map(([role,userId])=>({userId,userName:role+"账号",username:role+"账号",role,status:1,email:"",createTime:"2026-11-04T09:30:00"}));
  let tasks=restoreTask?[structuredClone(restoreTask)]:[],latestQuote=restoreTask?.status==="WAITING_CONFIRMATION"?structuredClone(restoreTask.facts):null;
  const fetch=async(path,options)=>{
    if(options.signal.aborted)throw new DOMException("离开","AbortError");
    const body=typeof options.body==="string"?JSON.parse(options.body):null,role=options.headers.get("Authorization")?.replace("Bearer fixture_","");
    calls.push({path,method:options.method,body,key:options.headers.get("Idempotency-Key")});
    const result=(data=null,code=200)=>new Response(JSON.stringify({code,data,message:code===200?"success":"受控失败"}),{headers:{"Content-Type":"application/json"}});
    if(path==="/auth/login/password"){
      const chosen=body.login.includes("#")?body.login.split("#")[1]:"USER";
      return result({token:"fixture_"+chosen,expiresInSec:3600,role:chosen,userId:roles[chosen]});
    }
    if(path==="/auth/logout")return result();
    if(path==="/user/current")return result(users.find(u=>u.role===role));
    if(path==="/user/poi")return result([]);
    if(path==="/user/loc")return result(null,404);
    if(path==="/user/admin/page")return result(paged(users));
    if(path==="/user/admin/create")return result("9100000000000000999");
    if(path==="/order/page")return result(paged([order]));
    if(/^\/order\/\d+$/.test(path))return result({...order,orderId:path.split("/")[2]});
    if(path==="/order/estimate")return result({estPrice:28.5});
    if(path==="/order")return result("9100000000000000998");
    if(path==="/ticket/my/page"||path==="/ticket/admin/page")return result(paged([ticket]));
    if(path==="/ticket/detail/"+ticket.ticketId)return result(ticket);
    if(path==="/ticket/admin/statistics")return result({pendingAssignCount:1,processingCount:0,todayCreatedCount:1,todayCompletedCount:0});
    if(path.startsWith("/rag/documents?"))return result(paged([doc]));
    if(path==="/rag/qa/page")return result(paged([{groupId:"9100000000000000801",questionMap:{"9100000000000000802":"取消规则"},answer:"开始前可以取消"}]));
    if(path==="/order/driver/location")return result({online:false,lng:null,lat:null});
    if(path==="/order/driver/current")return result(null);
    if(path.startsWith("/order/driver/tasks?"))return result([]);
    if(path==="/chat/v2/restore")return result(options.method==="POST"?{chatId:"chat_fixture_001",messages:[{role:"ASSISTANT",content:"已恢复行程"}],tasks}:!!restoreTask);
    if(path==="/chat/v2/newuuid")return result("chat_fixture_001");
    if(path.startsWith("/chat/v2/tasks/"))return result(tasks);
    if(path.startsWith("/chat/v2/c/")||path.startsWith("/chat/v2/r/")){
      if(body.prompt==="查看当前下单草稿"){
        const original=tasks.find(t=>t.intent==="ORDER"),query={taskId:"query_fixture_001",intent:"ORDER_QUERY",status:"COMPLETED",version:0,referenceTaskId:original.taskId,facts:{}};
        tasks=[...tasks.filter(t=>t.intent!=="ORDER_QUERY"),query];
        const events=[{type:"request",payload:{requestId:body.requestId,status:"RUNNING"}},{type:"task",payload:query},{type:"task",payload:original},{type:"message",payload:"当前草稿尚未创建订单"}];
        if(original.status==="WAITING_CONFIRMATION")events.push({type:"confirm",payload:JSON.stringify(latestQuote)});
        events.push({type:"request",payload:{requestId:body.requestId,status:"COMPLETED"}},{type:"task",payload:query},{type:"cursor",payload:{requestId:body.requestId,after:events.length+2}});
        return new Response(events.map(e=>"data:"+JSON.stringify(e)+"\n\n").join(""),{headers:{"Content-Type":"text/event-stream"}});
      }
      const approval=path.includes("/r/"),waiting=!approval&&body.prompt.includes("打车"),id=body.requestId;
      const task={taskId:waiting||approval?"task_fixture_001":"weather_fixture_001",intent:waiting||approval?"ORDER":"WEATHER",status:waiting?"WAITING_CONFIRMATION":"COMPLETED",version:1,facts:{}};
      if(waiting){task.confirmationId=id;latestQuote=structuredClone(quoteBody);task.facts=structuredClone(latestQuote);}
      if(approval)task.orderId="9100000000000000997";
      if(waiting||approval)tasks=[task];else tasks=[...tasks,task];
      const events=[{type:"request",payload:{requestId:id,status:"RUNNING"}},{type:"message",payload:approval?"订单已创建":waiting?"请核对行程":"北京今天晴。"}];
      if(waiting){events.push({type:"task",payload:task},{type:"confirm",payload:JSON.stringify(latestQuote)});}
      events.push({type:"request",payload:{requestId:id,status:waiting?"WAITING_CONFIRMATION":"COMPLETED"}},{type:"task",payload:task});
      events.push({type:"cursor",payload:{requestId:id,after:events.length}});
      return new Response(events.map(e=>"data:"+JSON.stringify(e)+"\n\n").join(""),{headers:{"Content-Type":"text/event-stream"}});
    }
    return result(null,404);
  };
  return {calls,fetch};
}
async function settle(){await new Promise(resolve=>nativeTimeout(resolve,25));}
async function wait(condition){for(let i=0;i<80;i++){if(condition())return;await settle();}assert.fail("页面未达到预期状态");}
const button=(doc,label,scope=doc.body)=>scope.querySelectorAll("button").find(n=>n.textContent===label);
async function navigate(env,name){globalThis.location.hash="/"+name;await settle();}

for(const role of Object.keys(roles))test(role+" 使用真实登录字段进入对应导航和全部页面",async()=>{
  const env=installDom(),fixture=backend();globalThis.fetch=fixture.fetch;
  await import("../../src/main/resources/static/assets/app.js?role="+role);
  await wait(()=>!!env.document.querySelector('input[name="login"]'));
  env.document.querySelector('input[name="login"]').value="fixture";
  env.document.querySelector('input[name="password"]').value="fixture-only";
  env.document.querySelector('select[name="role"]').value=role;
  await button(env.document,"登录").click();await settle();
  const login=fixture.calls.find(c=>c.path==="/auth/login/password");
  assert.equal(login.body.login,role==="USER"?"fixture":"fixture#"+role);
  assert.equal(login.body.role,undefined);
  const names={USER:["chat","orders","tickets","places","profile"],ADMIN:["overview","users","orders","tickets","knowledge","profile"],SUPPORT:["overview","tickets","orders","profile"],DRIVER:["driver","orders","tickets","profile"]}[role];
  assert.deepEqual(env.document.querySelector("nav").querySelectorAll("a").map(n=>n.href.replace("#/","")),names);
  for(const name of names){
    await navigate(env,name);
    assert.ok(env.app.textContent.length>50);
    assert.ok(!env.app.textContent.includes("页面无法打开"));
    assert.ok(!env.document.querySelectorAll(".notice.error").length,"页面存在读取错误："+env.app.textContent);
  }
  if(role==="USER"){
    await navigate(env,"orders");await button(env.document,"创建订单").click();await settle();
    const form=env.document.querySelector("dialog").querySelector("form");
    for(const [key,val]of Object.entries({startAddress:"北门",startLng:"116.3",startLat:"39.8",endAddress:"南站",endLng:"116.4",endLat:"39.9"}))form.elements.namedItem(key).value=val;
    await button(env.document,"预估费用",form).click();await settle();
    assert.ok(form.textContent.includes("¥28.50")||form.textContent.includes("￥28.50"));
    await button(env.document,"确认并创建订单",form).click();await settle();
    const create=fixture.calls.find(c=>c.path==="/order");
    assert.ok(create.key);assert.equal(create.body.userId,undefined);assert.equal(create.body.estPrice,undefined);
    for(const d of env.document.querySelectorAll("dialog"))d.close();
    await env.events.dispatchEvent({type:"pagehide"});
    await env.events.dispatchEvent({type:"pageshow",persisted:true});
    await wait(()=>!!env.document.querySelector(".nav-list"));
    assert.ok(!env.document.querySelectorAll(".notice.error").length);
  }
  await button(env.document,"退出").click();await settle();
  assert.ok(env.document.querySelector('input[name="login"]'));
  await env.events.dispatchEvent({type:"pagehide"});
});

test("出行助理按钮接入独立确认，切换询问天气保持订单报价",async()=>{
  const env=installDom(),fixture=backend();globalThis.fetch=fixture.fetch;
  await import("../../src/main/resources/static/assets/app.js?role=chat-wiring");
  env.document.querySelector('input[name="login"]').value="fixture";
  env.document.querySelector('input[name="password"]').value="fixture-only";
  await button(env.document,"登录").click();await settle();
  const send=async prompt=>{env.document.querySelector('textarea[name="prompt"]').value=prompt;await button(env.document,"发送消息 ↑").click();await settle();};
  await send("我想打车");
  await wait(()=>button(env.document,"查看并确认")&&!button(env.document,"查看并确认").disabled);
  await button(env.document,"查看并确认").click();await settle();
  assert.ok(!button(env.document,"确认下单",env.document.querySelector("dialog")).disabled);
  env.document.querySelector("dialog").close();
  await send("那边天气怎样");
  assert.equal(fixture.calls.filter(c=>c.path.startsWith("/chat/v2/c/")).at(-1).body.confirmationId,undefined);
  await wait(()=>!button(env.document,"查看并确认").disabled);
  await button(env.document,"查看并确认").click();await settle();
  const quoteId=fixture.calls.find(c=>c.path.startsWith("/chat/v2/c/")).body.requestId;
  await button(env.document,"确认下单").click();await settle();
  const confirm=fixture.calls.find(c=>c.path.startsWith("/chat/v2/r/"));
  assert.equal(confirm.body.confirmationId,quoteId);assert.equal(confirm.body.prompt,"确认这单");assert.equal(confirm.body.taskId,"task_fixture_001");
  await button(env.document,"查看历史报价").click();await settle();
  assert.ok(button(env.document,"确认下单",env.document.querySelector("dialog")).disabled);
  env.document.querySelector("dialog").close();
  await button(env.document,"退出").click();await env.events.dispatchEvent({type:"pagehide"});
});

test("恢复的报价从顶部打开原生确认弹窗，保留原报价身份",async()=>{
  const saved={taskId:"task_fixture_001",intent:"ORDER",status:"WAITING_CONFIRMATION",version:1,confirmationId:"restored_quote_001",facts:quoteBody};
  const env=installDom(),fixture=backend({restoreTask:saved});globalThis.fetch=fixture.fetch;
  await import("../../src/main/resources/static/assets/app.js?role=restored-quote");
  env.document.querySelector('input[name="login"]').value="fixture";
  env.document.querySelector('input[name="password"]').value="fixture-only";
  await button(env.document,"登录").click();await settle();
  await wait(()=>!!button(env.document,"恢复会话"));await button(env.document,"恢复会话").click();await settle();
  await wait(()=>!!env.document.querySelector(".current-draft")&&!button(env.document,"查看并确认").disabled);
  const view=fixture.calls.find(c=>c.path.startsWith("/chat/v2/c/"));
  assert.equal(view.body.prompt,"查看当前下单草稿");assert.equal(view.body.confirmationId,undefined);
  await button(env.document,"查看并确认",env.document.querySelector(".current-draft")).click();await settle();
  const modal=env.document.querySelector("dialog"),confirm=button(env.document,"确认下单",modal);
  assert.ok(modal.open);assert.ok(modal.querySelector(".draft-details"));assert.ok(modal.querySelector(".draft-footer"));assert.equal(confirm.disabled,false);
  await confirm.click();await settle();
  const approval=fixture.calls.find(c=>c.path.startsWith("/chat/v2/r/"));
  assert.equal(approval.body.confirmationId,saved.confirmationId);assert.equal(approval.body.taskId,saved.taskId);
  await button(env.document,"退出").click();await env.events.dispatchEvent({type:"pagehide"});
});

test("未报价及待核对的恢复草稿显示缺项和状态，不提供确认按钮",async()=>{
  for(const status of ["ACTIVE","QUARANTINED"]){
    const saved={taskId:"task_fixture_001",intent:"ORDER",status,version:0,facts:{START_ADDRESS:"北门"}};
    const env=installDom(),fixture=backend({restoreTask:saved});globalThis.fetch=fixture.fetch;
    await import("../../src/main/resources/static/assets/app.js?role=restored-"+status);
    env.document.querySelector('input[name="login"]').value="fixture";env.document.querySelector('input[name="password"]').value="fixture-only";
    await button(env.document,"登录").click();await settle();
    await wait(()=>!!button(env.document,"恢复会话"));await button(env.document,"恢复会话").click();await settle();
    await wait(()=>!!env.document.querySelector(".current-draft"));
    await button(env.document,status==="ACTIVE"?"查看草稿":"查看状态",env.document.querySelector(".current-draft")).click();await settle();
    const modal=env.document.querySelector("dialog");assert.ok(modal.textContent.includes("北门"));assert.ok(modal.textContent.includes("待补充"));assert.equal(button(env.document,"确认下单",modal),undefined);
    if(status==="QUARANTINED"){
      assert.ok(modal.textContent.includes("待核对"));assert.equal(fixture.calls.filter(c=>c.path.startsWith("/chat/v2/c/")).length,0);
    }
    modal.close();await button(env.document,"退出").click();await env.events.dispatchEvent({type:"pagehide"});
  }
});
