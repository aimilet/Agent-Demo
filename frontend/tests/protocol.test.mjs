/** 协议回归：验证大整数、分块事件、游标回滚与报价失效等会影响真实业务结果的边界。 */
import test from "node:test";
import assert from "node:assert/strict";
import {parseJson,longId,SseParser,EventJournal,textField,coordinate,localDateTime,passwordField,usernameField} from "../../src/main/resources/static/assets/protocol.js";
import {canConfirm,quoteData} from "../../src/main/resources/static/assets/chat-state.js";
import {orderBody,ticketBody,choice} from "../../src/main/resources/static/assets/creation.js";
import {realPolyline} from "../../src/main/resources/static/assets/driver.js";
import {validateDocument} from "../../src/main/resources/static/assets/knowledge.js";

const task={taskId:"order_001",intent:"ORDER",status:"WAITING_CONFIRMATION",version:2,confirmationId:"quote_001",facts:{}};
const quote={VEHICLE_TYPE:"1",IS_RESERVATION:"0",IS_EXPEDITED:"0",START_ADDRESS:"北京南站",START_LAT:"39.86",START_LNG:"116.38",END_ADDRESS:"天安门",END_LAT:"39.90",END_LNG:"116.40",EST_PRICE:"28.50"};
const event=(type,payload)=>({type,payload});
test("JSON 保留 Long 原值且不改变正文中的数字",()=>{
  const data=parseJson('{"id":9223372036854775807,"negative":-9223372036854775808,"text":"订单9223372036854775807与\\"引号\\"","price":28.5,"small":42}');
  assert.equal(data.id,"9223372036854775807");assert.equal(data.negative,"-9223372036854775808");assert.equal(data.price,28.5);assert.equal(data.small,42);assert.equal(data.text,'订单9223372036854775807与"引号"');
  assert.throws(()=>parseJson('{"id":123xx}'));
});
test("ID 拒绝超过 Long 和已丢精度的 Number",()=>{
  assert.equal(longId("9223372036854775807"),"9223372036854775807");
  assert.throws(()=>longId(9223372036854775807));assert.throws(()=>longId("9223372036854775808"));assert.throws(()=>longId("01"));assert.throws(()=>longId("../1"));
});
test("SSE 每字节分块仍正确处理中文、BOM、CRLF 和多行 data",()=>{
  const data=[];
  const parser=new SseParser(e=>data.push(e));
  const bytes=new TextEncoder().encode('\ufeff:heartbeat\r\ndata: {"type":"message",\r\ndata: "payload":"天气晴朗🌤"}\r\n\r\n');
  for(const byte of bytes)parser.feed(new Uint8Array([byte]));
  parser.finish();assert.deepEqual(data,[event("message","天气晴朗🌤")]);
});
test("SSE 缺少完整空行及非法 UTF-8 不能伪装成功",()=>{
  const parser=new SseParser(()=>assert.fail("不应接受半个事件"));
  parser.feed(new TextEncoder().encode('data:{"type":"message","payload":"半页"}\n'));
  assert.throws(()=>parser.finish());
  assert.throws(()=>new SseParser(()=>{}).feed(new Uint8Array([255])));
});
test("cursor 后的暂存文字断线回滚，重放不会重复拼接",()=>{
  const journal=new EventJournal("req_001");
  journal.apply(event("request",{requestId:"req_001",status:"RUNNING"}));
  journal.apply(event("message","第一段"));
  journal.apply(event("cursor",{requestId:"req_001",after:2}));
  journal.apply(event("message","未完整页面"));
  journal.rollback();assert.equal(journal.staged.text,"第一段");
  journal.apply(event("message","第二段"));
  journal.apply(event("request",{requestId:"req_001",status:"COMPLETED"}));
  journal.apply(event("cursor",{requestId:"req_001",after:4}));
  assert.equal(journal.committed.text,"第一段第二段");assert.equal(journal.finished(),true);
});
test("终态后仍接受任务和报价，只有 cursor 才可确认",()=>{
  const journal=new EventJournal("req_001");
  journal.apply(event("request",{requestId:"req_001",status:"WAITING_CONFIRMATION"}));
  journal.apply(event("task",task));journal.apply(event("confirm",JSON.stringify(quote)));
  assert.equal(journal.committed.quotes.length,0);assert.equal(journal.finished(),false);
  journal.apply(event("cursor",{requestId:"req_001",after:3}));
  const q=journal.committed.quotes[0];
  assert.equal(canConfirm(q,new Map([[task.taskId,task]])),true);
});
test("新任务快照没有确认 ID 时清除旧授权，版本和状态都要匹配",()=>{
  const journal=new EventJournal("req_001");
  journal.apply(event("task",task));journal.apply(event("confirm",JSON.stringify(quote)));journal.apply(event("cursor",{requestId:"req_001",after:2}));
  const q=journal.committed.quotes[0];
  for(const changed of [{...task,version:3},{...task,confirmationId:"new_quote"},{...task,status:"COMPLETED"},{...task,status:"QUARANTINED"}])assert.equal(canConfirm(q,new Map([[task.taskId,changed]])),false);
  journal.apply(event("task",{taskId:task.taskId,intent:"ORDER",status:"COMPLETED",version:2,facts:{}}));
  assert.equal(journal.staged.tasks[task.taskId].confirmationId,undefined);
  assert.equal(canConfirm(q,new Map(Object.entries(journal.staged.tasks))),false);
});
test("缺少任务绑定或报价路线不能生成有效确认卡片",()=>{
  const journal=new EventJournal("req_001");
  assert.throws(()=>journal.apply(event("confirm",JSON.stringify(quote))));
  assert.throws(()=>quoteData({...quote,END_LNG:""}));
  assert.equal(quoteData({...quote,EST_TIME:"1892"}).estTime,31);
  assert.equal(quoteData({...quote,EST_TIME:600}).estTime,10);
  assert.throws(()=>quoteData({...quote,EST_TIME:"NaN"}));
  assert.throws(()=>quoteData({...quote,EST_TIME:-1}));
  assert.equal(canConfirm({taskId:task.taskId,confirmationId:task.confirmationId,version:task.version,body:{EST_PRICE:12}},new Map([[task.taskId,task]])),false);
});
test("游标不能跨请求或倒退，任务 ID 不污染原型",()=>{
  const journal=new EventJournal("req_001");
  assert.throws(()=>journal.apply(event("cursor",{requestId:"req_other",after:1})));
  journal.apply(event("task",{...task,taskId:"__proto__"}));journal.apply(event("cursor",{requestId:"req_001",after:1}));
  assert.equal(Object.hasOwn(journal.committed.tasks,"__proto__"),true);assert.equal({}.intent,undefined);
  assert.throws(()=>journal.apply(event("cursor",{requestId:"req_001",after:0})));
});
test("正文、坐标、密码字节与本地时间执行边界校验",()=>{
  assert.equal(textField(" 多行\n描述 ","正文",20,true,true),"多行\n描述");
  assert.throws(()=>textField("\ud800","正文",10));assert.throws(()=>textField("a\u0000b","正文",10));
  assert.throws(()=>coordinate(""));assert.throws(()=>coordinate(91,true));
  assert.equal(localDateTime("2026-11-04T09:30"),"2026-11-04 09:30:00");
  assert.throws(()=>localDateTime("2026-02-31T09:30"));assert.throws(()=>localDateTime("2026-11-04T24:00"));
  assert.throws(()=>passwordField("汉".repeat(25),true));assert.equal(passwordField("汉".repeat(24),true),"汉".repeat(24));
  assert.equal(usernameField("测试账号"),"测试账号");assert.throws(()=>usernameField("账号@邮箱"));assert.throws(()=>usernameField("账号#ADMIN"));
  assert.throws(()=>usernameField("名".repeat(51)));
});
test("订单正文不允许客户端价格、身份，预约保持本地时间",()=>{
  const input={startAddress:"北门",startLat:"39.8",startLng:"116.3",endAddress:"南站",endLat:"39.9",endLng:"116.4",vehicleType:1,isReservation:1,isExpedited:0,scheduledTime:"2026-11-05T09:30",userId:"2",estPrice:1,creationKey:"forged"};
  const body=orderBody(input);
  assert.equal(body.scheduledTime,"2026-11-05 09:30:00");assert.equal(body.userId,undefined);assert.equal(body.estPrice,undefined);assert.equal(body.creationKey,undefined);
  assert.throws(()=>choice(true,[1],"车型"));assert.throws(()=>choice("",[0],"类型"));
});
test("工单关联订单保留 Long，高优先级只接受安全问题",()=>{
  const input={userType:1,orderId:"9223372036854775807",ticketType:4,priority:3,title:"安全问题",content:"请核对\n行程"};
  assert.equal(ticketBody(input).orderId,"9223372036854775807");
  assert.throws(()=>ticketBody({...input,ticketType:2}));
  assert.throws(()=>ticketBody({...input,content:"a".repeat(1537)}));
});
test("计费轨迹必须是实际坐标点格式，不接受缺失或越界点",()=>{
  assert.equal(realPolyline("116.3,39.8; 116.4,39.9"),"116.3,39.8;116.4,39.9");
  assert.throws(()=>realPolyline("116.3,39.8"));assert.throws(()=>realPolyline("116.3,39.8;181,39.9"));
});
test("上传文件校验扩展名、真实 UTF-8 与二进制控制字符",async()=>{
  const file=(name,bytes)=>({name,size:bytes.length,arrayBuffer:async()=>bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength)});
  const valid=file("运营手册.md",new TextEncoder().encode("# 手册\r\n服务规则"));
  assert.equal(await validateDocument(valid),valid);
  await assert.rejects(validateDocument(file("../手册.md",new TextEncoder().encode("规则"))));
  await assert.rejects(validateDocument(file("手册.txt",new Uint8Array([255,254]))));
  await assert.rejects(validateDocument(file("手册.txt",new Uint8Array([65,0,66]))));
});
