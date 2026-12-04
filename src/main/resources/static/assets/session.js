/** 标签页工作状态：令牌仅保留于 sessionStorage，创建重试保存原键/参数，按真实用户隔离会话引用。 */
import {parseJson,newId,longId,ROLES} from "./protocol.js";
const AUTH="taxiagent.auth";

export class Session {
  constructor(storage=globalThis.sessionStorage,onStorageError=()=>{}){this.storage=storage;this.onStorageError=onStorageError;this.uid=null;this.memory=new Map();}
  read(key,fallback=null){
    if(this.memory.has(key))return structuredClone(this.memory.get(key));
    try{const data=this.storage.getItem(key);const saved=data?parseJson(data):fallback;this.memory.set(key,saved);return structuredClone(saved);}
    catch(error){this.onStorageError("标签页状态无法读取，请重新登录");return fallback;}
  }
  write(key,data){
    this.memory.set(key,structuredClone(data));
    try{this.storage.setItem(key,JSON.stringify(data));}
    catch(error){this.onStorageError("标签页存储已满；刷新前请核对未完成的提交");}
  }
  auth(){
    const saved=this.read(AUTH);
    if(!saved)return null;
    if(typeof saved.token!=="string" || !/^[A-Za-z0-9_.-]{1,256}$/.test(saved.token) || !Object.hasOwn(ROLES,saved.role) || !Number.isSafeInteger(saved.expiresAt))return null;
    try{longId(saved.userId);}catch{return null;}
    return saved;
  }
  setAuth(data){
    if(!data || typeof data.token!=="string" || !/^[A-Za-z0-9_.-]{1,256}$/.test(data.token) || !Object.hasOwn(ROLES,data.role))throw new Error("登录身份格式不正确");
    const userId=longId(data.userId,"用户号");
    if(!Number.isSafeInteger(data.expiresInSec)||data.expiresInSec<=0||data.expiresInSec>31536000)throw new Error("登录有效期不正确");
    this.uid=userId;
    const saved={token:data.token,userId,role:data.role,expiresAt:Date.now()+data.expiresInSec*1000};
    this.write(AUTH,saved);return saved;
  }
  bind(uid){this.uid=longId(uid,"用户号");}
  clearAuth(){
    this.memory.delete(AUTH);
    try{this.storage.removeItem(AUTH);}
    catch(error){this.onStorageError("浏览器无法清除登录状态，请关闭此标签页");}
    this.uid=null;
  }
  key(suffix){if(!this.uid)throw new Error("尚未绑定用户");return"taxiagent.user."+this.uid+"."+suffix;}
  chats(){const saved=this.read(this.key("chats"),[]);return Array.isArray(saved)?saved.slice(-20):[];}
  saveChats(chats){this.write(this.key("chats"),chats.slice(-20));}
  actions(){const saved=this.read(this.key("actions"),{});return saved&&typeof saved==="object"&&!Array.isArray(saved)?saved:{};}
  /** 已有未知创建必须用原参数核对；内容修改不能悄悄换键变成第二笔创建。 */
  creation(kind,body) {
    if(!["order","ticket"].includes(kind))throw new Error("创建类型不正确");
    const actions=this.actions(),existing=actions[kind];
    if(existing){
      if(existing.kind!==kind||typeof existing.key!=="string"||!/^[A-Za-z0-9_-]{1,64}$/.test(existing.key)||!existing.body||typeof existing.body!=="object")throw new Error("原提交状态无法读取，请先核对业务记录");
      if(JSON.stringify(existing.body)!==JSON.stringify(body))throw new Error("上一次提交尚未核对，请先继续原提交");
      return existing;
    }
    const action={kind,key:newId(kind),body:structuredClone(body),createdAt:Date.now()};
    actions[kind]=action;this.write(this.key("actions"),actions);return action;
  }
  complete(kind){if(!["order","ticket"].includes(kind))throw new Error("创建类型不正确");const actions=this.actions();delete actions[kind];this.write(this.key("actions"),actions);}
}
