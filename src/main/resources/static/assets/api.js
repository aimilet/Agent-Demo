/** HTTP 客户端：按实际 Controller 路径调用，校验 Result、保留 Long，并提供一次提交与只读 SSE 观察。 */
import {API_PREFIX} from "./config.js";
import {parseJson, SseParser, longId, opaqueId} from "./protocol.js";

export class ApiError extends Error {
  constructor(message, code = 0, unknown = false) { super(message); this.name="ApiError";this.code=code;this.unknown=unknown; }
}

export class Api {
  constructor(onUnauthorized = () => {}) { this.token="";this.generation=0;this.controllers=new Set();this.onUnauthorized=onUnauthorized; }
  /** 身份改变后取消旧观察，旧返回不能污染下一位用户；取消观察不撤销后端工作。 */
  identity(token) {
    this.generation++;this.token=token || "";
    for(const c of this.controllers)c.abort();
    this.controllers.clear();
  }
  url(path) {
    if(typeof path!=="string" || !path.startsWith("/") || path.startsWith("//") || /[\r\n]/.test(path))throw new Error("接口路径不正确");
    return API_PREFIX+path;
  }
  async response(method,path,body,options={}) {
    const controller=new AbortController(),generation=this.generation,token=this.token;
    this.controllers.add(controller);
    const abort=()=>controller.abort();
    if(options.signal){
      if(options.signal.aborted)controller.abort();
      else options.signal.addEventListener("abort",abort,{once:true});
    }
    const headers=new Headers(options.headers || {});
    headers.set("Accept",options.stream?"text/event-stream":"application/json");
    if(token)headers.set("Authorization","Bearer "+token);
    let content=body;
    if(body!==undefined && !(body instanceof FormData)){headers.set("Content-Type","application/json");content=JSON.stringify(body);}
    try{
      const response=await fetch(this.url(path),{method,headers,body:content,signal:controller.signal,credentials:"omit",redirect:"error"});
      if(generation!==this.generation)throw new DOMException("身份已变化","AbortError");
      return {response,controller,generation,token,signal:options.signal,abort};
    }catch(error){
      this.controllers.delete(controller);
      options.signal?.removeEventListener("abort",abort);
      if(error.name==="AbortError")throw error;
      throw new ApiError("连接未完成，请核对已提交的操作后继续",0,method!=="GET");
    }
  }
  /** JSON 响应以业务 code 判断，HTTP 200 不代表写入成功。 */
  async readResult(context,method) {
    let object;
    try{object=parseJson(await context.response.text());}
    catch{throw new ApiError("服务返回的内容无法读取",context.response.status,method!=="GET");}
    if(context.generation!==this.generation)throw new DOMException("身份已变化","AbortError");
    if(!object || typeof object.code!=="number" || !Object.hasOwn(object,"data"))throw new ApiError("业务响应格式不正确",0,method!=="GET");
    if(!context.response.ok || object.code!==200){
      const code=object.code || context.response.status;
      if(code===401 && context.token===this.token)this.onUnauthorized();
      const message=code>=500?"服务暂时无法处理请求，请稍后核对结果":String(object.message || "操作未完成").slice(0,300);
      throw new ApiError(message,code,method!=="GET" && code>=500);
    }
    return object.data;
  }
  async send(method,path,body,options={}) {
    const context=await this.response(method,path,body,options);
    try{return await this.readResult(context,method);}
    finally{this.release(context);}
  }
  release(context){this.controllers.delete(context.controller);context.signal?.removeEventListener("abort",context.abort);}
  /** 浏览器 EventSource 不支持此项目 POST/认证头；这里逐块读取并交给协议解析器。 */
  async stream(method,path,body,onEvent,signal) {
    const context=await this.response(method,path,body,{stream:true,signal});
    try{
      if(!context.response.ok || !context.response.headers.get("Content-Type")?.includes("text/event-stream")){
        await this.readResult(context,method);
        throw new ApiError("服务没有返回对话事件",0,method!=="GET");
      }
      if(!context.response.body)throw new ApiError("浏览器无法读取事件流");
      const reader=context.response.body.getReader(),parser=new SseParser(event=>{
        if(context.generation!==this.generation)throw new DOMException("身份已变化","AbortError");
        onEvent(event);
      });
      try{while(true){const{done,value}=await reader.read();if(done)break;parser.feed(value);}parser.finish();}
      finally{reader.releaseLock();}
    }catch(error){
      if(error.name==="AbortError" || error instanceof ApiError)throw error;
      throw new ApiError("事件连接已中断，可以继续观察原请求",0,true);
    }finally{this.release(context);}
  }
  async download(path,name) {
    const context=await this.response("GET",path);
    try{
      if(!context.response.ok || context.response.headers.get("Content-Type")?.includes("application/json")){await this.readResult(context,"GET");throw new ApiError("原文件暂不可下载");}
      const blob=await context.response.blob();
      if(context.generation!==this.generation)throw new DOMException("身份已变化","AbortError");
      const url=URL.createObjectURL(blob),a=document.createElement("a");
      a.href=url;a.download=String(name||"document.txt").replace(/[\/\\\x00-\x1f]/g,"_");a.click();
      setTimeout(()=>URL.revokeObjectURL(url),1000);
    }finally{this.release(context);}
  }
}

export const query = params => {
  const q=new URLSearchParams();
  for(const[k,v]of Object.entries(params))if(v!==null&&v!==undefined&&v!=="")q.set(k,String(v));
  return q.size?"?"+q.toString():"";
};
export const routes = {
  order:id=>"/order/"+encodeURIComponent(longId(id,"订单号")),
  ticket:id=>"/ticket/detail/"+encodeURIComponent(opaqueId(id,"工单号",16)),
  doc:id=>"/rag/documents/"+encodeURIComponent(opaqueId(id,"文档号")),
};
