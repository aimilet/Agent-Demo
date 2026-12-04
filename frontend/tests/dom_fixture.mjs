/** 离线 DOM 替身：只覆盖本应用使用的节点与事件，供界面连接测试；不代替浏览器布局、焦点和原生控件验收。 */
export class FixtureNode {
  constructor(tag="#text",text=""){
    this.tagName=tag.toUpperCase();this.data=text;this.parentNode=null;this.childNodes=[];this.attributes={};this.events=new Map();this.dataset={};
    this.className="";this.id="";this.name="";this.type="";this.disabled=false;this.hidden=false;this.required=false;this.open=false;this.href="";this.download="";this.scrollTop=0;this.clientHeight=400;
    this.classList={add:c=>this.className=[...new Set([...this.className.split(" "),c])].join(" "),remove:c=>this.className=this.className.split(" ").filter(v=>v!==c).join(" "),toggle:c=>this.className.split(" ").includes(c)?this.classList.remove(c):this.classList.add(c)};
  }
  get value(){return this._value!==undefined?this._value:this.tagName==="SELECT"?this.children.find(c=>c.tagName==="OPTION")?.value||"":"";}
  set value(v){this._value=String(v??"");}
  get children(){return this.childNodes.filter(c=>c.tagName!=="#TEXT");}
  get childElementCount(){return this.children.length;}
  get isConnected(){let node=this;while(node.parentNode)node=node.parentNode;return node===globalThis.document?.body;}
  get scrollHeight(){return this.childNodes.length*100;}
  get textContent(){return this.tagName==="#TEXT"?this.data:this.childNodes.map(c=>c.textContent).join("");}
  set textContent(value){this.replaceChildren(new FixtureNode("#text",String(value)));}
  get elements(){return{namedItem:name=>this.descendants().find(n=>n.name===name)||null};}
  /** 原生 append/replaceChildren 不展开数组；只有应用 h() 明确负责展开业务子节点。 */
  append(...nodes){for(const input of nodes){const node=input instanceof FixtureNode?input:new FixtureNode("#text",String(input));node.remove();node.parentNode=this;this.childNodes.push(node);}}
  prepend(...nodes){const old=this.childNodes.slice();this.replaceChildren(...nodes,...old);}
  replaceChildren(...nodes){for(const c of this.childNodes)c.parentNode=null;this.childNodes=[];this.append(...nodes);}
  remove(){if(this.parentNode)this.parentNode.childNodes=this.parentNode.childNodes.filter(c=>c!==this);this.parentNode=null;}
  setAttribute(key,val){this.attributes[key]=String(val);if(key==="class")this.className=String(val);}
  getAttribute(key){return this.attributes[key]??(key==="class"?this.className:key in this?String(this[key]):null);}
  addEventListener(type,listener,options={}){const list=this.events.get(type)||[];list.push({listener,once:options.once===true});this.events.set(type,list);}
  removeEventListener(type,listener){this.events.set(type,(this.events.get(type)||[]).filter(r=>r.listener!==listener));}
  descendants(){return this.childNodes.flatMap(c=>[c,...c.descendants()]);}
  querySelectorAll(selector){return this.descendants().filter(n=>matches(n,selector));}
  querySelector(selector){return this.querySelectorAll(selector)[0]||null;}
  closest(selector){let n=this;while(n){if(matches(n,selector))return n;n=n.parentNode;}return null;}
  focus(){globalThis.document.activeElement=this;}
  reportValidity(){return this.descendants().filter(n=>n.required&&!n.disabled).every(n=>!!n.value);}
  reset(){for(const n of this.descendants())if(["INPUT","TEXTAREA","SELECT"].includes(n.tagName))n.value="";}
  showModal(){this.open=true;}
  close(){this.open=false;this.dispatchEvent({type:"close"});}
  async dispatchEvent(input){
    const event={...input,type:input.type,target:input.target||this,defaultPrevented:false,preventDefault(){this.defaultPrevented=true;}};
    for(const row of [...this.events.get(event.type)||[]]){if(row.once)this.removeEventListener(event.type,row.listener);await row.listener(event);}
    return !event.defaultPrevented;
  }
  async requestSubmit(){if(this.reportValidity())await this.dispatchEvent({type:"submit"});}
  async click(){
    if(this.disabled)return;
    const proceed=await this.dispatchEvent({type:"click"});
    if(proceed&&this.tagName==="BUTTON"&&this.type==="submit")await this.closest("form")?.requestSubmit();
    if(proceed&&this.tagName==="A"&&this.href.startsWith("#"))globalThis.location.hash=this.href;
  }
}
function matches(node,selector){
  if(node.tagName==="#TEXT")return false;
  if(selector.includes(","))return selector.split(",").some(s=>matches(node,s.trim()));
  const tag=/^[a-z]+/i.exec(selector)?.[0];if(tag&&node.tagName!==tag.toUpperCase())return false;
  const id=/#([\w-]+)/.exec(selector)?.[1];if(id&&node.id!==id)return false;
  for(const match of selector.matchAll(/\.([\w-]+)/g))if(!node.className.split(" ").includes(match[1]))return false;
  for(const match of selector.matchAll(/\[([\w-]+)(?:=["']?([^"'\]]+)["']?)?\]/g)){
    const actual=node.getAttribute(match[1]);if(actual===null||match[2]!==undefined&&actual!==match[2])return false;
  }
  if(selector.includes(":disabled")&&!node.disabled)return false;
  return true;
}
/** 每个角色使用独立文档、窗口和存储，避免一个案例复用上一账号的界面身份。 */
export function installDom(){
  const body=new FixtureNode("body"),app=new FixtureNode("div"),toasts=new FixtureNode("div");app.id="app";toasts.id="toasts";body.append(app,toasts);
  const document={body,title:"",createElement:tag=>new FixtureNode(tag),createTextNode:text=>new FixtureNode("#text",text),
    getElementById:id=>body.descendants().find(n=>n.id===id)||null,querySelector:s=>body.querySelector(s),querySelectorAll:s=>body.querySelectorAll(s)};
  const events=new FixtureNode("window");let hash="";
  const location={get hash(){return hash;},set hash(value){hash=value.startsWith("#")?value:"#"+value;queueMicrotask(()=>events.dispatchEvent({type:"hashchange"}));}};
  const storage=new Map();
  Object.assign(globalThis,{document,Node:FixtureNode,window:events,location,sessionStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v),removeItem:k=>storage.delete(k)}});
  globalThis.requestAnimationFrame=fn=>setTimeout(fn,0);
  globalThis.cancelAnimationFrame=id=>clearTimeout(id);
  return {document,app,events,storage};
}
