/** 后台总览和账号管理：统计取自工单接口，账号筛选、创建、编辑和批量操作沿用正式管理员权限。 */
import {h,heading,card,field,value,submit,button,dialog,confirmAction,empty,table,pagination,metric,toast,badge} from "./dom.js";
import {ROLES,longId,textField,emailField,passwordField,dateText,usernameField} from "./protocol.js";
import {resource,safe,pageData} from "./ui.js";
import {ticketColumns} from "./tickets.js";

/** 总览仅使用真实工单统计，并提供当前角色可访问的管理入口。 */
export function overviewView(ctx){
  const stats=resource(ctx,()=>ctx.api.send("GET","/ticket/admin/statistics"),data=>{
    if(!data||["pendingAssignCount","processingCount","todayCreatedCount","todayCompletedCount"].some(k=>!/^\d+$/.test(String(data[k]))))throw new Error("工单统计格式不正确");
    return h("div",{className:"metrics"},metric("待分配工单",data.pendingAssignCount,"需要认领与分配","warning"),metric("处理中工单",data.processingCount,"正在跟进的服务问题"),metric("今日新工单",data.todayCreatedCount,"今日创建的工单"),metric("今日完成",data.todayCompletedCount,"今日完成处理的工单"));
  });
  const recent=resource(ctx,async()=>pageData(await ctx.api.send("POST","/ticket/admin/page",{current:1,size:5,status:0})),(data,refresh)=>data.records.length?table(ticketColumns(ctx,refresh),data.records,t=>t.ticketId):empty("待分配工单已处理完","当前没有待分配工单。"));
  const links=ctx.profile.role==="ADMIN"?[["users","○","账号管理","管理乘客、司机与客服账号"],["orders","▤","订单管理","查询行程与订单费用"],["tickets","☏","客服工单","认领、分配与处理问题"],["knowledge","▧","知识库","维护问答并上传原始文档"]]:[["tickets","☏","客服工作台","认领与回复用户工单"],["orders","▤","订单查询","查看服务问题关联的行程"]];
  return h("div",{},heading(ctx.profile.role==="ADMIN"?"管理总览":"工作总览","你好，"+ctx.profile.username+"。查看当前客服工作量，开始今天的工作。",[button("刷新",safe(async()=>{await Promise.all([stats.refresh(),recent.refresh()]);}))]),stats.host,card("待分配工单",recent.host,button("进入工单池",()=>ctx.navigate("tickets"),"text")),card("常用入口",h("div",{className:"quick-links"},links.map(([key,icon,title,desc])=>h("a",{className:"quick-link",href:"#/"+key},h("span",{"aria-hidden":"true"},icon),h("div",{},h("strong",{},title),h("small",{},desc)))))));
}

/** 新建账号不发送后端未支持的邮箱字段，编辑密码留空表示保持当前密码。 */
function userEditor(ctx,user,refresh){
  const form=h("form",{className:"form"},field("用户名","username",{required:true,maxLength:50,value:user?.userName||"",autocomplete:"off"}),field("角色","role",{options:Object.entries(ROLES),value:user?.role||"USER"}));
  if(user)form.append(field("邮箱","email",{type:"email",maxLength:100,value:user.email||""}));
  form.append(field(user?"新密码（可选）":"初始密码","password",{type:"password",required:!user,minLength:6,maxLength:72,autocomplete:"new-password",hint:user?"留空保留当前密码。":"至少 6 个字符，不超过 72 个 UTF-8 字节。"}));
  const d=dialog(user?"编辑账号":"创建账号",form);
  submit(form,"保存账号",async()=>{
    const username=usernameField(value(form,"username")),role=value(form,"role");
    if(!Object.hasOwn(ROLES,role))throw new Error("角色不正确");
    const raw=value(form,"password");
    if(user){
      await ctx.api.send("POST","/user/admin/update",{userId:longId(user.userId),username,email:emailField(value(form,"email"),true)||null,password:raw?passwordField(raw,true):null,role});
    }else{
      longId(await ctx.api.send("POST","/user/admin/create",{userName:username,password:passwordField(raw,true),role}),"用户号");
    }
    d.close();toast("账号已保存");await refresh();
  });
}
/** 分页筛选与批量操作均保留完整用户编号，不向前端授予额外角色权限。 */
export function usersView(ctx){
  let current=1,username="",role="",deleted=false;
  const selected=new Set(),bulk=h("div",{className:"toolbar"});
  const filters=h("form",{className:"filter-row"},field("用户名","username",{maxLength:50,placeholder:"搜索用户名"}),field("角色","role",{options:[["","全部角色"],...Object.entries(ROLES)]}),field("账号范围","deleted",{options:[["false","正常账号"],["true","已删除账号"]]}),h("button",{type:"submit",className:"button secondary"},"筛选"));
  const refreshBulk=()=>{bulk.querySelectorAll("button").forEach(b=>b.disabled=!selected.size||deleted);};
  const mutate=(action,label,ids)=>confirmAction(label,label+"选中的 "+ids.length+" 个账号。",async()=>{
    const result=await ctx.api.send("POST","/user/admin/"+action,{userIds:ids.map(id=>longId(id))});
    if(!Number.isSafeInteger(result)||result<0)throw new Error("账号操作结果未确认，请刷新列表");
    toast(result?"已更新 "+result+" 个账号":"没有账号发生变更");selected.clear();await r.refresh();
  },action==="delete");
  for(const [action,label] of [["activate","批量启用"],["disable","批量禁用"],["delete","批量删除"]])bulk.append(button(label,()=>mutate(action,label,[...selected]),action==="delete"?"danger":"secondary",{disabled:true}));
  const r=resource(ctx,async()=>{
    selected.clear();refreshBulk();
    return pageData(await ctx.api.send("POST","/user/admin/page",{current,size:20,username:username||null,role:role||null,deleted}));
  },(data,refresh)=>{
    const columns=[
      {label:"选择",render:u=>h("input",{type:"checkbox",disabled:deleted,"aria-label":"选择账号 "+u.userName,onchange:e=>{const id=longId(u.userId);if(e.target.checked)selected.add(id);else selected.delete(id);refreshBulk();}})},
      {label:"账号",render:u=>h("div",{},h("div",{className:"cell-title"},u.userName),h("div",{className:"id-text"},u.userId))},
      {label:"邮箱",render:u=>u.email||"—"},
      {label:"角色",render:u=>badge(ROLES[u.role]||"未知")},
      {label:"状态",render:u=>badge(deleted?"已删除":u.status===1?"启用":"禁用",!deleted&&u.status===1?"success":"neutral")},
      {label:"创建时间",render:u=>dateText(u.createTime)},
      {label:"操作",render:u=>deleted?"—":h("div",{className:"toolbar"},button("编辑",()=>userEditor(ctx,u,refresh),"text"),button(u.status===1?"禁用":"启用",()=>mutate(u.status===1?"disable":"activate",u.status===1?"禁用账号":"启用账号",[u.userId]),"text"))},
    ];
    return h("div",{},data.records.length?table(columns,data.records,u=>u.userId):empty("没有找到账号","调整搜索条件后重试。"),pagination(data,next=>{current=next;refresh();}));
  });
  filters.addEventListener("submit",safe(async e=>{e.preventDefault();username=textField(value(filters,"username"),"用户名",50,false);role=value(filters,"role");deleted=value(filters,"deleted")==="true";current=1;await r.refresh();}));
  return h("div",{},heading("账号管理","统一维护普通用户、司机、客服和管理员账号。",[button("创建账号",()=>userEditor(ctx,null,r.refresh),"primary"),button("刷新",safe(r.refresh))]),card("",h("div",{},filters,bulk,r.host)));
}
