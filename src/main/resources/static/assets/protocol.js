/** 协议与校验：无损读取 Long 标识、解析 POST SSE 和验证字段；API、聊天及各表单共用。 */
const LONG_MAX = 9223372036854775807n;
export const TERMINAL = new Set(["COMPLETED", "YIELDED", "WAITING_CONFIRMATION", "FAILED", "INTERRUPTED", "CANCELLED"]);
export const ROLES = Object.freeze({ USER: "普通用户", DRIVER: "司机", SUPPORT: "客服", ADMIN: "管理员" });
export const ORDER_STATUS = Object.freeze({10:"待接单",20:"司机已接单",30:"司机已到达",40:"行程中",50:"待支付",60:"已支付",90:"已取消"});
export const TICKET_STATUS = Object.freeze({0:"待分配",1:"处理中",2:"待用户确认",3:"已完成",4:"已关闭"});
export const TICKET_TYPES = Object.freeze({1:"物品遗失",2:"费用争议",3:"服务投诉",4:"安全问题",5:"其他问题"});
export const VEHICLES = Object.freeze({1:"快车",2:"优享",3:"专车"});
export const INTENTS = Object.freeze({ORDER:"下单",WEATHER:"天气查询",DAILY:"日常咨询",RULES:"规则查询",ORDER_QUERY:"订单查询",SUPPORT:"客服处理",OTHER:"对话",DANGER:"请求检查",COORDINATOR:"协作处理"});

/** 只改写字符串之外的超出安全整数范围的 JSON 数字，保留 ID 的完整十进制值。 */
export function parseJson(text) {
  if (typeof text !== "string" || text.length > 16 * 1024 * 1024) throw new Error("响应内容超过读取限制");
  let out = "", i = 0;
  while (i < text.length) {
    if (text[i] === '"') {
      const start = i++;
      let closed = false;
      while (i < text.length) {
        if (text[i] === "\\") { i += 2; continue; }
        if (text[i++] === '"') { closed = true; break; }
      }
      if (!closed) throw new Error("响应 JSON 字符串不完整");
      out += text.slice(start, i);
    } else if (text[i] === "-" || /\d/.test(text[i])) {
      const match = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(text.slice(i));
      if (!match || match[0].length > 128) throw new Error("响应数字格式不正确");
      const raw = match[0];
      if (!/[.eE]/.test(raw) && (BigInt(raw) > BigInt(Number.MAX_SAFE_INTEGER) || BigInt(raw) < BigInt(Number.MIN_SAFE_INTEGER))) out += JSON.stringify(raw);
      else out += raw;
      i += raw.length;
    } else out += text[i++];
  }
  return JSON.parse(out);
}

/** 业务编号始终作为字符串使用，禁止经过 Number 再拼进请求。 */
export function longId(value, label = "编号", zero = false) {
  if(typeof value==="number"&&!Number.isSafeInteger(value))throw new Error(label+"不能使用已丢失精度的数字");
  const s = String(value ?? "");
  if (!(zero ? /^(0|[1-9]\d{0,18})$/ : /^[1-9]\d{0,18}$/).test(s) || BigInt(s) > LONG_MAX) throw new Error(label + "格式不正确");
  return s;
}
export function opaqueId(value, label = "请求标识", max = 64) {
  if (typeof value !== "string" || !new RegExp("^[A-Za-z0-9_-]{1," + max + "}$").test(value)) throw new Error(label + "格式不正确");
  return value;
}

/** 密码和正文拒绝孤立代理项；正文是否允许换行由各接口决定。 */
export function wellFormed(value) {
  for (let i = 0; i < value.length; i++) {
    const c = value.charCodeAt(i);
    if (c >= 0xd800 && c <= 0xdbff) {
      const next = value.charCodeAt(++i);
      if (!(next >= 0xdc00 && next <= 0xdfff)) return false;
    } else if (c >= 0xdc00 && c <= 0xdfff) return false;
  }
  return true;
}
export function textField(value, label, max, required = true, multiline = false) {
  const raw = String(value ?? "");
  if (raw.length > max || !wellFormed(raw) || [...raw].some(c => /[\x00-\x1f\x7f-\x9f]/.test(c) && !(multiline && (c === "\n" || c === "\t")))) throw new Error(label + "超过长度限制或包含无效字符");
  const clean = raw.trim();
  if (required && !clean) throw new Error("请填写" + label);
  return clean;
}
export function passwordField(value, newPassword = false) {
  const raw = String(value ?? "");
  if (!wellFormed(raw) || raw.length < (newPassword ? 6 : 1) || new TextEncoder().encode(raw).length > 72) throw new Error(newPassword ? "密码至少 6 个字符，且不超过 72 个 UTF-8 字节" : "请输入有效密码");
  return raw;
}
export function coordinate(value, latitude = false) {
  const raw = String(value ?? "").trim(), n = Number(raw), max = latitude ? 90 : 180;
  if (!raw || !/^-?\d+(?:\.\d+)?$/.test(raw) || !Number.isFinite(n) || Math.abs(n) > max) throw new Error((latitude ? "纬度" : "经度") + "超出有效范围");
  return n;
}
export function emailField(value, optional = false) {
  const s = textField(value, "邮箱", 100, !optional);
  if (s && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(s)) throw new Error("邮箱格式不正确");
  return s;
}
/** 用户名不能混入邮箱或角色分隔符，避免生成无法按登录协议使用的账号。 */
export function usernameField(value){
  const name=textField(value,"用户名",50);
  if(/[@#]/.test(name))throw new Error("用户名不能包含 @ 或 #");
  return name;
}
export function newId(prefix = "req") {
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  return prefix + "_" + [...bytes].map(v => v.toString(16).padStart(2, "0")).join("");
}
export function money(value) {
  if (value === null || value === undefined || value === "") return "—";
  const n = Number(value);
  return Number.isFinite(n) ? new Intl.NumberFormat("zh-CN", {style:"currency",currency:"CNY"}).format(n) : "—";
}
export function count(value) {
  if (value === null || value === undefined) return "—";
  try { return new Intl.NumberFormat("zh-CN").format(BigInt(String(value))); }
  catch { return "—"; }
}
export function dateText(value) {
  if (!value) return "—";
  return String(value).replace("T", " ").replace(/\.\d+$/, "").slice(0, 19);
}
/** 本地会话的毫秒时间使用浏览器时区显示，服务端无时区日期仍由 dateText 原样展示。 */
export function timestampText(value){
  if(!Number.isSafeInteger(value))return "—";
  const date=new Date(value);
  if(Number.isNaN(date.getTime()))return "—";
  return new Intl.DateTimeFormat("zh-CN",{year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",hour12:false}).format(date);
}
export function localDateTime(value) {
  if (!value) return null;
  const match=/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(value);
  if(!match)throw new Error("时间格式不正确");
  const parts=match.slice(1).map(n=>Number(n||0)),[year,month,day,hour,minute,second]=parts;
  const date=new Date(0);date.setUTCFullYear(year,month-1,day);date.setUTCHours(hour,minute,second,0);
  if(year<1||date.getUTCFullYear()!==year||date.getUTCMonth()!==month-1||date.getUTCDate()!==day||date.getUTCHours()!==hour||date.getUTCMinutes()!==minute||date.getUTCSeconds()!==second)throw new Error("时间格式不正确");
  return value.replace("T", " ") + (value.length === 16 ? ":00" : "");
}

/** 按 UTF-8、CR/LF、注释和多行 data 规则解码 SSE；没有空行的尾部不作为完整事件。 */
export class SseParser {
  constructor(onEvent) {
    this.onEvent = onEvent;
    this.decoder = new TextDecoder("utf-8", {fatal:true});
    this.buffer = "";
    this.data = [];
    this.dataChars = 0;
    this.first = true;
    this.skipLf = false;
  }
  feed(bytes) { this.push(this.decoder.decode(bytes, {stream:true})); }
  push(chunk) {
    if (this.first && chunk.length) { this.first = false; if (chunk[0] === "\ufeff") chunk = chunk.slice(1); }
    for (const c of chunk) {
      if (this.skipLf) { this.skipLf = false; if (c === "\n") continue; }
      if (c === "\r" || c === "\n") {
        this.line(this.buffer); this.buffer = "";
        if (c === "\r") this.skipLf = true;
      } else {
        this.buffer += c;
        if (this.buffer.length > 4 * 1024 * 1024) throw new Error("事件长度超过限制");
      }
    }
  }
  line(line) {
    if (!line) {
      if (this.data.length) this.onEvent(parseJson(this.data.join("\n")));
      this.data = []; this.dataChars = 0;
      return;
    }
    if (line[0] === ":") return;
    const split = line.indexOf(":"), field = split < 0 ? line : line.slice(0, split);
    let value = split < 0 ? "" : line.slice(split + 1);
    if (value[0] === " ") value = value.slice(1);
    if (field === "data") {
      this.dataChars += value.length;
      if (this.dataChars > 4 * 1024 * 1024) throw new Error("事件长度超过限制");
      this.data.push(value);
    }
  }
  finish() {
    this.push(this.decoder.decode());
    if (this.buffer || this.data.length) throw new Error("事件流在完整页面前中断");
  }
}

/** 一页事件先展示到暂存视图，cursor 才提交；重连回滚该页，避免拼接重放文本。 */
export class EventJournal {
  constructor(requestId) {
    this.requestId = opaqueId(requestId);
    this.cursor = "0";
    this.committed = this.empty();
    this.staged = this.empty();
    this.pending = 0;
  }
  empty() { return {text:"",status:"QUEUED",accepted:false,error:"",tools:[],tasks:{},quotes:[],runs:{},plan:null,binding:null}; }
  apply(event) {
    if (!event || typeof event !== "object" || typeof event.type !== "string") throw new Error("事件格式不正确");
    const p = event.payload, s = this.staged;
    if (event.type === "cursor") {
      if (!p || p.requestId !== this.requestId) throw new Error("事件游标不属于当前请求");
      const next = longId(p.after, "事件游标", true);
      if (BigInt(next) < BigInt(this.cursor) || (next === this.cursor && this.pending)) throw new Error("事件游标没有覆盖当前页面");
      this.cursor = next; this.committed = structuredClone(s); this.pending = 0;
      return true;
    }
    this.pending++;
    if (event.type === "request") {
      if (!p || p.requestId !== this.requestId || typeof p.status !== "string") throw new Error("请求事件关联不正确");
      s.accepted = true; s.status = p.status;
    } else if (event.type === "message") {
      if (typeof p !== "string" || s.text.length + p.length > 1000000) throw new Error("回复内容超过显示限制");
      s.text += p;
    } else if (event.type === "error") s.error = String(p ?? "请求未完成").slice(0, 1000);
    else if (event.type === "tool_start" || event.type === "notify") {
      const message = typeof p === "string" ? (INTENTS[p] || p) : "正在处理";
      if (s.tools.at(-1) !== message) s.tools = [...s.tools.slice(-23), message.slice(0, 200)];
    } else if (event.type === "task") {
      this.task(p);
    } else if (event.type === "confirm") {
      if (typeof p !== "string" || !s.binding) throw new Error("确认卡片缺少所属任务");
      const body = parseJson(p);
      if(!body||typeof body!=="object"||Array.isArray(body))throw new Error("订单报价格式不正确");
      s.quotes = s.quotes.filter(q => q.taskId !== s.binding.taskId);
      s.quotes.push({...s.binding, body});
    } else if (event.type === "plan") s.plan = p;
    else if (event.type === "task_run") {
      if (p && p.taskId && Number.isInteger(p.nodeIndex) && p.nodeIndex >= 0 && p.nodeIndex < 4) {
        if(s.runs[String(p.nodeIndex)]?.taskId&&s.runs[String(p.nodeIndex)].taskId!==p.taskId)throw new Error("专家任务身份发生变化");
        s.runs[String(p.nodeIndex)] = {...s.runs[String(p.nodeIndex)],...p};
        if (p.task) this.task(p.task);
      }
    }
    return false;
  }
  task(p) {
    if (!p || typeof p.taskId !== "string" || !["ACTIVE","WAITING_CONFIRMATION","COMPLETED","CANCELLED","QUARANTINED"].includes(p.status)) throw new Error("任务事件格式不正确");
    opaqueId(p.taskId, "任务标识", 36);
    longId(p.version,"草稿版本",true);
    Object.defineProperty(this.staged.tasks,p.taskId,{value:{...p},enumerable:true,writable:true,configurable:true});
    this.staged.binding=null;
    if (p.confirmationId) {
      this.staged.binding = {taskId:opaqueId(p.referenceTaskId || p.taskId, "订单任务", 36),confirmationId:opaqueId(p.confirmationId),version:p.version};
    }
  }
  rollback() { this.staged = structuredClone(this.committed); this.pending = 0; }
  finished() { return this.pending === 0 && TERMINAL.has(this.committed.status); }
}
