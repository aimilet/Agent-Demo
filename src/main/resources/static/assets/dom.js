/** 安全 DOM 与公共组件：数据一律作为文本插入，各业务视图共享按钮、表单、表格、弹窗与分页。 */
import {count} from "./protocol.js";

/** 仅接受节点或文本，禁止把接口内容传给 innerHTML 或字符串事件属性。 */
export function h(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props || {})) {
    if (value === null || value === undefined) continue;
    if (["innerHTML","outerHTML","srcdoc"].includes(key)) throw new Error("不允许插入 HTML 字符串");
    if (key.startsWith("on")) {
      if (typeof value !== "function") throw new Error("事件处理器必须是函数");
      node.addEventListener(key.slice(2).toLowerCase(), value);
    } else if (key === "className") node.className = value;
    else if (key === "dataset") Object.assign(node.dataset, value);
    else if (key in node && !key.startsWith("aria")) node[key] = value;
    else node.setAttribute(key, String(value));
  }
  const append = child => {
    if (child === null || child === undefined || child === false) return;
    if (Array.isArray(child)) child.forEach(append);
    else node.append(child instanceof Node ? child : document.createTextNode(String(child)));
  };
  children.forEach(append);
  return node;
}
export function button(label, action, kind = "secondary", props = {}) {
  return h("button",{type:"button",className:"button "+kind,onclick:action,...props},label);
}
export function badge(text, tone = "neutral") { return h("span",{className:"badge "+tone},text); }
export function note(text, tone = "info") { return h("div",{className:"notice "+tone,role:tone==="error"?"alert":"status"},text); }
export function heading(title, subtitle = "", actions = []) {
  return h("div",{className:"page-heading"},h("div",{},h("p",{className:"eyebrow"},"TAXIAGENT WORKSPACE"),h("h1",{},title),subtitle&&h("p",{className:"subtitle"},subtitle)),h("div",{className:"toolbar"},actions));
}
export function card(title, body, extra = null) {
  return h("section",{className:"card"},title&&h("div",{className:"card-heading"},h("h2",{},title),extra),body);
}
export function empty(title, message = "这里还没有记录", action = null) {
  return h("div",{className:"empty-state"},h("span",{className:"empty-symbol","aria-hidden":"true"},"◇"),h("h3",{},title),h("p",{},message),action);
}
export function loading(message = "正在读取…") {
  return h("div",{className:"loading",role:"status"},h("span",{className:"spinner","aria-hidden":"true"}),message);
}
export function toast(message, tone = "success") {
  const box = document.getElementById("toasts");
  if (!box) return;
  const item = h("div",{className:"toast "+tone,role:tone==="error"?"alert":"status"},String(message).slice(0,300));
  box.append(item); setTimeout(()=>item.remove(),5000);
}

/** 原生控件与明确标签配对，浏览器负责必填、数值和邮箱校验。 */
export function field(label, name, opts = {}) {
  const id = "field-"+name+"-"+Math.random().toString(36).slice(2,8);
  const {options, textarea = false, hint, ...attrs} = opts;
  let input;
  if (options) {
    input = h("select",{id,name,...attrs}, options.map(([value,text])=>h("option",{value},text)));
    if (attrs.value !== undefined) input.value = String(attrs.value);
  } else input = h(textarea?"textarea":"input",{id,name,type:textarea?undefined:"text",...attrs});
  return h("label",{className:"field",htmlFor:id},h("span",{className:"field-label"},label),input,hint&&h("small",{className:"field-hint"},hint));
}
export function value(form, name) { return form.elements.namedItem(name)?.value ?? ""; }
export function errors(form) {
  const box = h("div",{className:"form-error",role:"alert",hidden:true});
  form.prepend(box);
  return message => { box.textContent = String(message || ""); box.hidden = !message; };
}
/** 防止重复提交；异常留在当前表单，不以默认成功掩盖失败。 */
export function submit(form, label, action) {
  const setError = errors(form), send = h("button",{type:"submit",className:"button primary"},label);
  form.append(h("div",{className:"form-actions"},send));
  form.addEventListener("submit",async event=>{
    event.preventDefault();
    if (!form.reportValidity() || send.disabled) return;
    setError(""); send.disabled = true; send.textContent = "正在处理…";
    try { await action(); }
    catch (error) { if (error.name !== "AbortError") setError(error.message || "操作未完成"); }
    finally { send.disabled = false; send.textContent = label; }
  });
  return send;
}

/** 弹窗使用浏览器原生 dialog，统一焦点、关闭和清理。 */
export function dialog(title, content, size = "") {
  const element = h("dialog",{className:"dialog "+size},h("div",{className:"dialog-heading"},h("h2",{},title),button("×",()=>element.close(),"icon",{"aria-label":"关闭弹窗"})),content);
  document.body.append(element);
  element.addEventListener("close",()=>element.remove(),{once:true});
  element.addEventListener("click",event=>{if(event.target===element && !element.querySelector("button[type=submit]:disabled")) element.close();});
  element.showModal(); return element;
}
export function confirmAction(title, message, action, dangerous = false) {
  const form=h("form",{className:"form"},h("p",{className:"dialog-description"},message));
  const d=dialog(title,form);
  const send=submit(form,dangerous?"确认操作":"确认",async()=>{await action();d.close();});
  if(dangerous)send.className="button danger";
  return d;
}
export function table(columns, rows, rowKey = row => row.id) {
  return h("div",{className:"table-scroll"},h("table",{className:"data-table"},h("thead",{},h("tr",{},columns.map(c=>h("th",{scope:"col"},c.label)))),h("tbody",{},rows.map(row=>h("tr",{dataset:{rowId:String(rowKey(row))}},columns.map(c=>h("td",{},c.render(row))))))));
}
export function pagination(page, change) {
  const current=Number(page.current || page.page || 1),size=Number(page.size || 20);
  const total=BigInt(String(page.total ?? 0)),pages=(total+BigInt(size)-1n)/BigInt(size);
  return h("div",{className:"pagination"},h("span",{className:"muted"},"共 "+count(total)+" 条"),h("div",{className:"toolbar"},button("上一页",()=>change(current-1),"secondary",{disabled:current<=1}),h("span",{},"第 "+current+" 页"),button("下一页",()=>change(current+1),"secondary",{disabled:BigInt(current)>=pages})));
}
export function keyValue(items) {
  return h("dl",{className:"key-values"},items.map(([label,val])=>h("div",{},h("dt",{},label),h("dd",{},val ?? "—"))));
}
export function metric(label, number, hint = "", tone = "") {
  return h("div",{className:"metric "+tone},h("span",{className:"metric-label"},label),h("strong",{},count(number)),h("small",{},hint));
}
