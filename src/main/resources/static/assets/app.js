/** 应用入口：完成认证、真实身份校验与角色导航，组装业务视图并在切换身份时清理旧观察。 */
import {Api} from "./api.js";
import {Session} from "./session.js";
import {ROLES,longId,textField,passwordField,emailField,usernameField} from "./protocol.js";
import {h,button,field,value,submit,toast,loading,note} from "./dom.js";
import {safe} from "./ui.js";
import {chatView} from "./chat.js";
import {ordersView} from "./orders.js";
import {ticketsView} from "./tickets.js";
import {usersView,overviewView} from "./admin.js";
import {knowledgeView} from "./knowledge.js";
import {driverView} from "./driver.js";
import {profileView,placesView} from "./profile.js";

const NAV={
  USER:[["chat","✦","出行助理"],["orders","▤","我的订单"],["tickets","☏","我的工单"],["places","⌖","常用地点"],["profile","○","个人资料"]],
  DRIVER:[["driver","◈","司机工作台"],["orders","▤","我的订单"],["tickets","☏","我的工单"],["profile","○","个人资料"]],
  SUPPORT:[["overview","◫","工作总览"],["tickets","☏","客服工作台"],["orders","▤","订单查询"],["profile","○","个人资料"]],
  ADMIN:[["overview","◫","管理总览"],["users","○","账号管理"],["orders","▤","订单管理"],["tickets","☏","客服工单"],["knowledge","▧","知识库"],["profile","○","个人资料"]],
};
const VIEWS={chat:chatView,orders:ordersView,tickets:ticketsView,places:placesView,profile:profileView,driver:driverView,overview:overviewView,users:usersView,knowledge:knowledgeView};
const root=document.getElementById("app");
const session=new Session(globalThis.sessionStorage,message=>toast(message,"error"));
let context=null,disposers=[],expiryTimer=null,authSerial=0;
const api=new Api(()=>endSession("登录已失效，请重新登录"));

/** 页面切换仅中止观察；已入队的业务操作继续由后端执行。 */
function leavePage(){
  for(const dispose of disposers.splice(0)){try{dispose();}catch{toast("页面观察清理未完成","error");}}
  for(const d of document.querySelectorAll("dialog"))d.close();
}
function endSession(message=""){
  authSerial++;leavePage();clearTimeout(expiryTimer);
  context?.presence?.dispose();context=null;api.identity("");session.clearAuth();
  loginView();if(message)toast(message,"error");
}
function brand(){
  return h("div",{className:"brand"},h("span",{className:"brand-mark"},"T"),h("div",{className:"brand-word"},"TaxiAgent",h("small",{},"智能出行 · 协作工作台")));
}

/** 导航权限来自 /user/current，登录表单的角色仅用于拼接后端账号名。 */
function renderRoute(){
  if(!context)return;
  leavePage();
  const nav=NAV[context.profile.role];
  const requested=location.hash.replace(/^#\/?/,"").split("/")[0];
  const active=nav.some(n=>n[0]===requested)?requested:nav[0][0];
  const current=nav.find(n=>n[0]===active);
  const shell=h("div",{className:"shell"});
  const sidebar=h("aside",{className:"sidebar"},brand(),h("p",{className:"nav-caption"},"工作空间"));
  const links=h("nav",{className:"nav-list","aria-label":"主要导航"},nav.map(([key,icon,label])=>h("a",{href:"#/"+key,className:"nav-link"+(key===active?" active":""),"aria-current":key===active?"page":null,onclick:()=>shell.classList.remove("nav-open")},h("span",{className:"nav-icon","aria-hidden":"true"},icon),label)));
  sidebar.append(links,h("div",{className:"sidebar-bottom"},h("div",{className:"sidebar-divider"}),h("strong",{},ROLES[context.profile.role]+"工作空间"),h("p",{},"出行与服务，顺畅衔接。")));
  const main=h("main",{className:"main"});
  const top=h("header",{className:"topbar"},
    h("div",{className:"row"},button("☰",()=>shell.classList.toggle("nav-open"),"icon mobile-menu",{"aria-label":"打开导航"}),h("div",{className:"breadcrumb"},ROLES[context.profile.role]+" / ",h("strong",{},current[2]))),
    h("div",{className:"account"},h("div",{className:"avatar"},String(context.profile.username||"T").slice(0,1)),
      h("div",{},h("div",{className:"account-name"},context.profile.username),h("div",{className:"account-role"},ROLES[context.profile.role])),
      button("退出",safe(async()=>{await api.send("POST","/auth/logout");endSession();}),"text")));
  const page=h("div",{className:"page"+(active==="chat"?" page-chat":""),id:"page"});
  main.append(top,page);shell.append(sidebar,main);root.replaceChildren(shell);
  try{page.append(VIEWS[active](context));}catch(error){page.replaceChildren(note(error.message||"页面无法打开","error"));}
  document.title=current[2]+" · TaxiAgent";
}

/** 登录响应与当前用户必须一致，再将令牌保存到此标签页。 */
async function acceptLogin(data,serial){
  if(serial!==authSerial)return;
  if(!data||typeof data.token!=="string"||!Object.hasOwn(ROLES,data.role))throw new Error("登录身份格式不正确");
  api.identity(data.token);
  try{
    const profile=await api.send("GET","/user/current");
    if(serial!==authSerial)return;
    if(!profile||profile.role!==data.role||longId(profile.userId)!==longId(data.userId))throw new Error("当前账号身份与登录信息不一致");
    const saved=session.setAuth(data);openWorkspace(profile,saved);
  }catch(error){if(serial===authSerial)api.identity("");throw error;}
}
function openWorkspace(profile,saved){
  session.bind(profile.userId);
  context={api,session,profile,presence:null,
    onLeave:fn=>disposers.push(fn),
    navigate:key=>{if(location.hash==="#/"+key)renderRoute();else location.hash="/"+key;},
    setProfile:next=>{
      if(!next||next.role!==context.profile.role||longId(next.userId)!==session.uid)throw new Error("账号身份发生变化，请重新登录");
      context.profile=next;renderRoute();
    }};
  clearTimeout(expiryTimer);
  expiryTimer=setTimeout(()=>endSession("登录已到期，请重新登录"),Math.min(saved.expiresAt-Date.now(),2147483647));
  renderRoute();
}

/** 密码、邮箱登录、注册和忘记密码均调用正式认证入口，不自动发送验证码。 */
function loginView(mode="password"){
  document.title="登录 · TaxiAgent";
  const hero=h("section",{className:"login-hero"},brand(),
    h("div",{className:"login-intro"},h("p",{className:"hero-label"},"YOUR JOURNEY, CONNECTED"),
      h("h1",{},"每一次出行，",h("br"),"从一句话开始。"),
      h("p",{},"安排一段行程，了解目的地天气，或处理订单问题。一个工作台，让出行与服务顺畅衔接。"),
      h("div",{className:"hero-feature"},h("span",{},"✦"),"自然对话，随时切换问题"),
      h("div",{className:"hero-feature"},h("span",{},"⌖"),"行程信息，清楚掌握"),
      h("div",{className:"hero-feature"},h("span",{},"▧"),"客服与知识库，统一管理")),
    h("div",{className:"login-footer"},"TAXIAGENT · SMART MOBILITY"));
  const box=h("div",{className:"login-box"});
  const titles={password:"欢迎回来",email:"邮箱验证码登录",register:"创建出行账号",reset:"重置登录密码"};
  box.append(h("p",{className:"eyebrow"},"LET'S GET STARTED"),h("h1",{},titles[mode]),h("p",{className:"subtitle"},mode==="register"?"注册普通用户账号，开始使用出行服务。":mode==="reset"?"使用账号邮箱验证身份并设置新密码。":"登录你的账号，进入专属工作空间。"));
  if(mode==="password"||mode==="email")box.append(h("div",{className:"tabs"},button("密码登录",()=>loginView("password"),mode==="password"?"selected":""),button("邮箱验证码",()=>loginView("email"),mode==="email"?"selected":"")));
  const form=h("form",{className:"form",autocomplete:"on"});
  if(mode==="password"){
    form.append(field("账号","login",{required:true,maxLength:128,autocomplete:"username",placeholder:"用户名或邮箱"}),
      field("密码","password",{type:"password",required:true,maxLength:72,autocomplete:"current-password",placeholder:"请输入密码"}),
      field("登录入口","role",{options:[["USER","普通用户"],["DRIVER","司机"],["SUPPORT","客服"],["ADMIN","管理员"]],hint:"后台账号由管理员创建"}));
    submit(form,"登录",async()=>{
      const login=textField(value(form,"login"),"账号",128),role=value(form,"role");
      if(!Object.hasOwn(ROLES,role))throw new Error("登录入口不正确");
      if(login.includes("#"))throw new Error("请填写账号，并在登录入口中选择角色");
      if(role!=="USER"&&login.includes("@"))throw new Error("司机、客服和管理员请使用用户名登录");
      const serial=++authSerial;
      const data=await api.send("POST","/auth/login/password",{login:role==="USER"?login:login+"#"+role,password:passwordField(value(form,"password"))});
      await acceptLogin(data,serial);
    });
  }else{
    form.append(field("邮箱","email",{type:"email",required:true,maxLength:100,autocomplete:"email",placeholder:"name@example.com"}));
    const send=button("发送验证码",safe(async()=>{
      const email=emailField(value(form,"email"));send.disabled=true;
      try{
        await api.send("POST","/auth/email-code",{email,scene:mode==="register"?"REGISTER":mode==="reset"?"RESET_PASSWORD":"LOGIN"});
        toast("验证码已发送，请查看邮箱");
        let left=60;send.textContent=left+" 秒后重发";
        const timer=setInterval(()=>{left--;send.textContent=left>0?left+" 秒后重发":"发送验证码";if(left<=0||!send.isConnected){clearInterval(timer);send.disabled=false;}},1000);
      }catch(error){send.disabled=false;throw error;}
    }));
    form.append(h("div",{className:"inline-control"},field("验证码","code",{required:true,pattern:"[0-9]{6}",maxLength:6,inputMode:"numeric",autocomplete:"one-time-code"}),send));
    if(mode==="register")form.append(field("用户名","username",{required:true,maxLength:50,autocomplete:"username",placeholder:"设置你的用户名"}));
    if(mode!=="email")form.append(field("新密码","password",{type:"password",required:true,minLength:6,maxLength:72,autocomplete:"new-password",hint:"至少 6 个字符，不超过 72 个 UTF-8 字节"}));
    submit(form,mode==="email"?"登录":mode==="register"?"注册账号":"重置密码",async()=>{
      const email=emailField(value(form,"email")),code=value(form,"code");
      if(!/^\d{6}$/.test(code))throw new Error("请输入 6 位数字验证码");
      if(mode==="email"){
        const serial=++authSerial;
        await acceptLogin(await api.send("POST","/auth/login/email-code",{email,code}),serial);
      }else if(mode==="register"){
        await api.send("POST","/auth/register",{email,code,password:passwordField(value(form,"password"),true),username:usernameField(value(form,"username"))});
        loginView();toast("注册完成，请登录");
      }else{
        await api.send("POST","/auth/password/reset",{email,code,newPassword:passwordField(value(form,"password"),true)});
        loginView();toast("密码已重置，请重新登录");
      }
    });
  }
  box.append(form,h("div",{className:"login-links"},
    button(mode==="register"||mode==="reset"?"返回登录":"注册账号",()=>loginView(mode==="register"||mode==="reset"?"password":"register"),"text"),
    (mode==="password"||mode==="email")&&button("忘记密码",()=>loginView("reset"),"text")),
    h("p",{className:"login-security"},"登录状态保留在当前标签页。公共设备使用完毕后请退出。"));
  root.replaceChildren(h("div",{className:"login-page"},hero,h("section",{className:"login-panel"},box)));
}

/** 刷新后先在线校验身份；网络失败保留原登录，可显式重试，不渲染未经校验的管理界面。 */
async function boot(){
  const saved=session.auth();
  if(!saved||saved.expiresAt<=Date.now()){session.clearAuth();loginView();return;}
  const serial=++authSerial;api.identity(saved.token);root.replaceChildren(loading("正在核验登录身份…"));
  try{
    const profile=await api.send("GET","/user/current");
    if(serial!==authSerial)return;
    if(!profile||profile.role!==saved.role||longId(profile.userId)!==saved.userId)throw new Error("登录身份发生变化，请重新登录");
    openWorkspace(profile,saved);
  }catch(error){
    if(serial!==authSerial||error.name==="AbortError")return;
    root.replaceChildren(h("div",{className:"boot-screen"},note(error.message,"error"),h("div",{className:"toolbar"},button("重新核验",boot,"primary"),button("返回登录",()=>endSession()))));
  }
}
window.addEventListener("hashchange",renderRoute);
window.addEventListener("pagehide",()=>{leavePage();context?.presence?.dispose();api.identity("");});
/** 浏览器从页面缓存返回时重新核验身份，恢复观察和司机心跳所需的登录上下文。 */
window.addEventListener("pageshow",event=>{if(event.persisted)boot();});
boot();
