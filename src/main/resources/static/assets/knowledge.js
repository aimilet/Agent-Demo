/** 管理员知识库：维护 FAQ、上传 UTF-8 TXT/Markdown、跟踪真实构建状态与查看混合检索来源。 */
import {h,heading,card,field,value,submit,button,dialog,confirmAction,empty,table,pagination,keyValue,note,toast,badge} from "./dom.js";
import {longId,textField,dateText,count} from "./protocol.js";
import {routes,query} from "./api.js";
import {resource,safe,pageData} from "./ui.js";

const DOC_STATUS={QUEUED:"等待构建",INDEXING:"正在构建",READY:"可检索",FAILED:"构建失败"};
const docBadge=state=>badge(DOC_STATUS[state]||"未知状态",state==="READY"?"success":state==="FAILED"?"error":"info");

/** 浏览器只做输入校验，原始文件仍原样上传，最终格式与大小由后端验证。 */
export async function validateDocument(file){
  if(!file||file.size<1||file.size>2*1024*1024)throw new Error("请选择大小不超过 2 MiB 的文件");
  const name=textField(file.name,"文件名",128);
  if(!/\.(txt|md)$/i.test(name)||name.startsWith(".")||name.includes("..")||/[\\/]/.test(name))throw new Error("请使用有效的 .txt 或 .md 文件名");
  let content;
  try{content=new TextDecoder("utf-8",{fatal:true}).decode(await file.arrayBuffer());}catch{throw new Error("文件必须使用 UTF-8 编码");}
  content=content.replace(/\r\n?/g,"\n");
  if(!content.trim()||[...content].length>1000000||[...content].some(c=>/[\x00-\x1f\x7f-\x9f]/.test(c)&&c!=="\n"&&c!=="\t"))throw new Error("文档正文为空、过长或含有二进制控制字符");
  return file;
}
/** 原文件通过单文件 multipart 提交，构建状态继续由后台文档任务维护。 */
function uploadDocument(ctx,refresh){
  const form=h("form",{className:"form"},note("支持 UTF-8 的 TXT / Markdown，单个文件不超过 2 MiB。上传后后台构建，状态变为“可检索”后进入知识检索。"),
    field("文档标题（可选）","title",{maxLength:128,placeholder:"默认使用文件名"}),
    field("原始文档","file",{type:"file",accept:".txt,.md,text/plain,text/markdown",required:true}));
  const d=dialog("上传原始文档",form);
  submit(form,"上传文档",async()=>{
    const file=await validateDocument(form.elements.namedItem("file").files[0]),title=textField(value(form,"title"),"文档标题",128,false),body=new FormData();
    body.append("file",file,file.name);if(title)body.append("title",title);
    const result=await ctx.api.send("POST","/rag/documents",body);
    if(!result?.document?.documentId||typeof result.reused!=="boolean")throw new Error("上传结果尚未确认，请刷新文档列表核对");
    d.close();toast(result.reused?"已找到相同原文，正在读取构建状态":"原文已上传，后台正在构建");await refresh();
  });
}
/** 按文档身份读取构建详情，认证附件下载与内容展示分开处理。 */
async function documentDetail(ctx,id){
  const r=resource(ctx,()=>ctx.api.send("GET",routes.doc(id)),data=>{
    if(!data?.documentId)throw new Error("文档详情格式不正确");
    return h("div",{},h("div",{className:"row between"},h("h3",{},data.title),docBadge(data.status)),h("p",{className:"subtitle"},data.fileName),keyValue([["文档号",data.documentId],["文件大小",count(data.sizeBytes)+" 字节"],["正文字符",count(data.textChars)],["行数",count(data.lineCount)],["片段数",count(data.chunkCount)],["更新时间",dateText(data.updatedAt)]]),data.failure&&note(data.failure,"error"),h("div",{className:"toolbar detail-actions"},button("刷新状态",safe(r.refresh)),button("下载原文",safe(()=>ctx.api.download(routes.doc(data.documentId)+"/original",data.fileName)),"primary")));
  });
  dialog("文档构建状态",r.host,"large");
}
/** 多种问法共用一个答案，每行输入在提交前独立校验。 */
function qaCreate(ctx,refresh){
  const form=h("form",{className:"form"},field("问题表述","questions",{textarea:true,required:true,maxLength:5120,hint:"每行一种问法，最多 20 行，每行不超过 255 个字符。",placeholder:"如何取消订单？\n行程开始前可以取消吗？"}),field("统一答案","answer",{textarea:true,required:true,maxLength:16000,placeholder:"填写这些问题共用的答案"}));
  const d=dialog("新增知识问答",form,"large");
  submit(form,"保存问答",async()=>{
    const questions=[...new Set(value(form,"questions").split(/\r?\n/).filter(q=>q.trim()).map(q=>textField(q,"问题",255)))];
    if(!questions.length||questions.length>20)throw new Error("请填写 1～20 种问题表述");
    await ctx.api.send("POST","/rag/qa/add",{questions,answer:textField(value(form,"answer"),"答案",16000,true,true)});
    d.close();toast("知识问答已保存");await refresh();
  });
}
/** 分别维护问题和整组答案，沿用后端的向量更新与删除协议。 */
function qaEdit(ctx,group,refresh){
  const groupId=longId(group.groupId,"问答组编号");
  const questions=h("div",{className:"question-list"});
  for(const [id,question] of Object.entries(group.questionMap||{})){
    questions.append(h("div",{className:"question-line"},h("span",{},question),h("div",{className:"toolbar"},button("编辑",()=>{
      const form=h("form",{className:"form"},field("问题表述","question",{textarea:true,required:true,maxLength:255,value:question}));
      const edit=dialog("编辑问题",form);
      submit(form,"保存问题",async()=>{
        await ctx.api.send("POST","/rag/admin/qa/update-question",{questionId:longId(id,"问题编号"),question:textField(value(form,"question"),"问题表述",255)});
        edit.close();d.close();toast("问题与检索向量已更新");await refresh();
      });
    },"text"),button("删除",()=>confirmAction("删除问题","删除这一种问法；其他问法可继续检索到相同答案。",async()=>{
      await ctx.api.send("POST","/rag/admin/qa/delete",{groupIds:[],questionIds:[longId(id,"问题编号")]});d.close();toast("问题已删除");await refresh();
    },true),"text"))));
  }
  const form=h("form",{className:"form"},field("统一答案","answer",{textarea:true,required:true,maxLength:16000,value:group.answer||""}));
  const content=h("div",{},questions,form);
  const d=dialog("编辑知识问答",content,"large");
  submit(form,"保存答案",async()=>{
    await ctx.api.send("POST","/rag/admin/qa/update-answer",{groupId,answer:textField(value(form,"answer"),"答案",16000,true,true)});
    d.close();toast("答案已更新");await refresh();
  });
}

/** 检索证据按类型显示答案或原文片段，文档来源保留标题、章节和行号。 */
function evidence(hit){
  const source=hit.source||{},doc=hit.kind==="DOCUMENT";
  return h("article",{className:"search-evidence"},h("div",{className:"row"},badge(doc?"原文片段":"问答",doc?"info":"success"),h("small",{className:"muted"},doc?String(source.fileName||"")+" · 第 "+String(source.startLine??"—")+"～"+String(source.endLine??"—")+" 行":"问答组 "+String(source.groupId||""))),
    h("h3",{},doc?source.title||source.fileName:source.question||"知识问答"),doc&&source.section&&h("p",{className:"subtitle"},source.section),h("p",{className:"body-text"},hit.content));
}
/** 三个原生标签入口共用知识库接口；只有构建中的文档列表自动轮询。 */
export function knowledgeView(ctx){
  let tab="documents",docPage=1,qaPage=1,groupId="",poll=null;
  const tabs=h("div",{className:"tabs knowledge-tabs"}),content=h("div");
  const stopPoll=()=>{clearTimeout(poll);poll=null;};
  ctx.onLeave(stopPoll);
  const documents=()=>{
    const r=resource(ctx,async()=>{stopPoll();return pageData(await ctx.api.send("GET","/rag/documents"+query({page:docPage,size:10})));},(data,refresh)=>{
      if(data.records.some(d=>["QUEUED","INDEXING"].includes(d.status)))poll=setTimeout(()=>{if(r.host.isConnected)refresh();},5000);
      const columns=[
        {label:"文档",render:d=>h("div",{className:"file-row"},h("span",{className:"file-icon","aria-hidden":"true"},"▧"),h("div",{},h("div",{className:"cell-title"},d.title),h("div",{className:"id-text"},d.fileName)))},
        {label:"状态",render:d=>docBadge(d.status)},
        {label:"原文",render:d=>count(d.lineCount)+" 行"},
        {label:"片段",render:d=>count(d.chunkCount)},
        {label:"更新时间",render:d=>dateText(d.updatedAt)},
        {label:"操作",render:d=>h("div",{className:"toolbar"},button("详情",safe(()=>documentDetail(ctx,d.documentId)),"text"),button("下载",safe(()=>ctx.api.download(routes.doc(d.documentId)+"/original",d.fileName)),"text"))},
      ];
      return h("div",{},data.records.length?table(columns,data.records,d=>d.documentId):empty("上传你的第一份原文","服务规则、运营手册或长篇说明均可作为知识来源。"),pagination(data,next=>{docPage=next;refresh();}));
    });
    return h("div",{},h("div",{className:"toolbar section-actions"},button("上传原始文档",()=>uploadDocument(ctx,r.refresh),"primary"),button("刷新",safe(r.refresh))),card("",r.host));
  };
  const faq=()=>{
    const filters=h("form",{className:"filter-row"},field("问答组编号","groupId",{maxLength:19,inputMode:"numeric",placeholder:"可选：按编号查找",value:groupId}),h("button",{type:"submit",className:"button secondary"},"查询"));
    const r=resource(ctx,async()=>pageData(await ctx.api.send("POST","/rag/qa/page",{page:qaPage,size:10,groupId:groupId||null})),(data,refresh)=>h("div",{},data.records.length?table([
      {label:"问题表述",render:q=>h("div",{className:"cell-title"},Object.values(q.questionMap||{}).slice(0,3).join(" / "),h("div",{className:"id-text"},q.groupId))},
      {label:"答案",render:q=>h("p",{className:"cell-title"},String(q.answer||"").slice(0,100))},
      {label:"操作",render:q=>h("div",{className:"toolbar"},button("编辑",()=>qaEdit(ctx,q,refresh),"text"),button("删除整组",()=>confirmAction("删除问答组","此组问题和答案将从知识检索中删除。",async()=>{
        await ctx.api.send("POST","/rag/admin/qa/delete",{groupIds:[longId(q.groupId)],questionIds:[]});toast("问答组已删除");await refresh();
      },true),"text"))},
    ],data.records,q=>q.groupId):empty("暂无知识问答","将常见问题的多种表述归到同一份答案。"),pagination(data,next=>{qaPage=next;refresh();})));
    filters.addEventListener("submit",safe(async e=>{e.preventDefault();const input=value(filters,"groupId").trim();groupId=input?longId(input,"问答组编号"):"";qaPage=1;await r.refresh();}));
    return h("div",{},h("div",{className:"toolbar section-actions"},button("新增问答",()=>qaCreate(ctx,r.refresh),"primary"),button("刷新",safe(r.refresh))),card("",h("div",{},filters,r.host)));
  };
  const search=()=>{
    const results=h("div",{},empty("试一试知识检索","输入用户可能提出的问题，查看命中的问答和原文片段。"));
    const form=h("form",{className:"form"},field("检索问题","question",{required:true,maxLength:2000,placeholder:"例如：接单后取消订单如何收费？"}));
    submit(form,"检索知识库",async()=>{
      const data=await ctx.api.send("GET","/rag/search"+query({question:textField(value(form,"question"),"检索问题",2000)}));
      if(!Array.isArray(data))throw new Error("检索响应格式不正确");
      if(form.isConnected)results.replaceChildren(data.length?h("div",{},data.map(evidence)):empty("没有检索到相关内容","可以调整提问方式，或补充对应的知识资料。"));
    });
    return h("div",{},card("混合检索",form),card("检索结果",results));
  };
  const select=next=>{stopPoll();tab=next;tabs.replaceChildren(...[["documents","原始文档"],["faq","知识问答"],["search","检索验证"]].map(([key,label])=>button(label,()=>select(key),key===tab?"selected":"")));content.replaceChildren(tab==="documents"?documents():tab==="faq"?faq():search());};
  select(tab);
  return h("div",{},heading("知识库","维护客服知识来源，让回答可以追溯到具体问题或原文位置。"),tabs,content);
}
