/** 个人资料与常用地点：只展示后端已有字段，用户位置使用字符串坐标，常用地点供手动下单复用。 */
import {h,heading,card,field,value,submit,button,dialog,confirmAction,empty,keyValue,toast,badge} from "./dom.js";
import {resource} from "./ui.js";
import {ROLES,textField,passwordField,emailField,coordinate,longId,dateText,usernameField} from "./protocol.js";

/** 绑定当前身份编辑资料；保存后重新读取真实用户，禁止改变前端身份。 */
export function profileView(ctx){
  const p=ctx.profile;
  const info=h("form",{className:"form"},
    h("div",{className:"profile-header"},h("div",{className:"avatar"},String(p.username||"T").slice(0,1)),h("div",{},h("h2",{},p.username),h("p",{className:"subtitle"},ROLES[p.role]+" · "+p.userId))),
    h("div",{className:"form-grid"},field("用户名","username",{required:true,maxLength:50,value:p.username||""}),field("邮箱","email",{type:"email",maxLength:100,value:p.email||""})));
  submit(info,"保存资料",async()=>{
    await ctx.api.send("POST","/user/current/update",{username:usernameField(value(info,"username")),email:emailField(value(info,"email"),true)||null});
    ctx.setProfile(await ctx.api.send("GET","/user/current"));toast("个人资料已保存");
  });
  const password=h("form",{className:"form"},field("新密码","password",{type:"password",required:true,minLength:6,maxLength:72,autocomplete:"new-password"}),field("再次输入","repeat",{type:"password",required:true,minLength:6,maxLength:72,autocomplete:"new-password"}));
  submit(password,"更新密码",async()=>{
    const next=passwordField(value(password,"password"),true);
    if(next!==value(password,"repeat"))throw new Error("两次密码输入不一致");
    await ctx.api.send("POST","/user/current/password/reset",{password:next});
    password.reset();toast("密码已更新");
  });
  const host=h("div",{},heading("个人资料","管理账号信息与登录密码。"),h("div",{className:"grid two"},card("账号信息",info),card("登录密码",password)),card("账号记录",keyValue([["账号创建",dateText(p.createTime)],["最近登录",dateText(p.lastLoginTime)]])));
  if(p.role==="USER"){
    const r=resource(ctx,async()=>{
      try{return await ctx.api.send("GET","/user/loc");}catch(error){if(error.code===404)return null;throw error;}
    },data=>{
      const form=h("form",{className:"form"},field("当前位置名称","address",{maxLength:255,required:true,value:data?.address||"",placeholder:"例如：学校北门"}),
        h("div",{className:"form-grid"},field("经度","longitude",{required:true,inputMode:"decimal",value:data?.longitude||"",placeholder:"-180 ～ 180"}),field("纬度","latitude",{required:true,inputMode:"decimal",value:data?.latitude||"",placeholder:"-90 ～ 90"})),
        h("p",{className:"field-hint"},"请填写高德地图坐标，供助理识别“这里”等地点。"));
      submit(form,"保存当前位置",async()=>{
        const longitude=String(coordinate(value(form,"longitude"))),latitude=String(coordinate(value(form,"latitude"),true));
        await ctx.api.send("POST","/user/loc",{longitude,latitude,address:textField(value(form,"address"),"位置名称",255)});
        toast("当前位置已保存");
      });
      return form;
    });
    host.append(card("我的当前位置",r.host));
  }
  return host;
}

/** 创建与编辑使用同一表单，实体编号始终保留为十进制字符串。 */
function placeEditor(ctx,place,refresh){
  const form=h("form",{className:"form"},
    h("div",{className:"form-grid"},field("地点标签","poiTag",{required:true,maxLength:32,value:place?.poiTag||"",placeholder:"家 / 公司 / 常去的地方"}),field("地点名称","poiName",{required:true,maxLength:128,value:place?.poiName||""})),
    field("详细地址","poiAddress",{required:true,maxLength:255,value:place?.poiAddress||""}),
    h("div",{className:"form-grid"},field("经度","longitude",{required:true,inputMode:"decimal",value:place?.longitude??""}),field("纬度","latitude",{required:true,inputMode:"decimal",value:place?.latitude??""})),
    h("p",{className:"field-hint"},"使用高德地图坐标，方便在下单表单中直接选择此地点。"));
  const d=dialog(place?"编辑地点":"添加常用地点",form);
  submit(form,"保存地点",async()=>{
    const body={poiTag:textField(value(form,"poiTag"),"地点标签",32),poiName:textField(value(form,"poiName"),"地点名称",128),poiAddress:textField(value(form,"poiAddress"),"详细地址",255),longitude:coordinate(value(form,"longitude")),latitude:coordinate(value(form,"latitude"),true)};
    if(place)body.id=longId(place.id,"地点编号");
    await ctx.api.send(place?"PUT":"POST","/user/poi",body);d.close();toast("地点已保存");await refresh();
  });
}
/** 展示个人地点集合，编辑与删除后读取服务端最新列表。 */
export function placesView(ctx){
  const r=resource(ctx,()=>ctx.api.send("GET","/user/poi"),(list,refresh)=>{
    if(!Array.isArray(list))throw new Error("地点列表格式不正确");
    return list.length?h("div",{className:"grid two"},list.map(p=>card("",h("div",{},h("div",{className:"row between"},h("h2",{},p.poiName),badge(p.poiTag)),h("p",{className:"subtitle"},p.poiAddress),h("p",{className:"id-text"},String(p.longitude)+"，"+String(p.latitude)),h("div",{className:"toolbar"},button("编辑",()=>placeEditor(ctx,p,refresh),"text"),button("删除",()=>confirmAction("删除地点","删除“"+p.poiName+"”后，可重新添加。",async()=>{await ctx.api.send("DELETE","/user/poi/"+longId(p.id));toast("地点已删除");await refresh();},true),"text")))))):empty("保存你的常用地点","添加家、公司或常去的地方，让下次出行更方便。",button("添加地点",()=>placeEditor(ctx,null,refresh),"primary"));
  });
  return h("div",{},heading("常用地点","告诉助理“回家”或“去公司”，也可以在下单表单中选择这些地点。",[button("添加地点",()=>placeEditor(ctx,null,r.refresh),"primary")]),r.host);
}
