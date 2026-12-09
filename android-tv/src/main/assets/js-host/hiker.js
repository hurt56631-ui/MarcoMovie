// Experimental Hiker movie adapter, implemented against the public rule format.
// Use the existing isolated, deadline-bound QuickJS host; no import-time execution.
(function(g) {
  'use strict';
  const str = x => x == null ? '' : String(x);
  const obj = x => x && typeof x === 'object' && !Array.isArray(x) ? x : {};
  const http = x => /^https?:\/\/[^/\s?#]+/i.test(str(x));
  const media = x => /\.(m3u8|mp4|mkv|webm|mov|mpd|ts|m4v|flv|mp3|m4a|aac|flac)(?:[?#]|$)/i.test(x);
  const plain = x => str(x).replace(/<[^>]*>/g, '').replace(/[“”‘’]{2}/g, '').trim();
  const safeTitle = x => plain(x).replace(/#/g,'＃').replace(/\$/g,'＄');
  const error = message => { throw new Error('海阔规则：' + message); };
  const MAX_ROWS = 300, MAX_ID = 24000, MAX_DEPTH = 8, MAX_RESULT_CHARS = 2 * 1024 * 1024;
  const execute = new Function('scope','code','with (scope) { return eval(code); }');
  const js = code => str(code).replace(/^\.?js:/,'');
  const isJs = code => /^\.?js:/.test(str(code));
  function pack(item) {
    const id = 'hk:' + encodeURIComponent(JSON.stringify(item));
    if (id.length > MAX_ID) error('影视链接过长');
    return id;
  }
  function unpack(id) {
    if (typeof id !== 'string' || !id.startsWith('hk:') || id.length > MAX_ID) error('影视编号无效');
    let item;
    try { item = JSON.parse(decodeURIComponent(id.slice(3))); } catch (_) { error('影视编号损坏'); }
    if (!item || typeof item.url !== 'string' || !item.url || typeof item.title !== 'string') error('影视编号缺少必要字段');
    return item;
  }
  function headers(value) {
    const out = {};
    for (const k of Object.keys(obj(value))) {
      const v = str(value[k]);
      if (/^(user-agent|referer|origin|cookie|authorization|accept|content-type)$/i.test(k) &&
          v.length <= 16384 && !/[\r\n]/.test(v)) out[k] = v;
    }
    return out;
  }
  function requestHeaders(value) {
    const out=Object.create(null);
    for(const k of Object.keys(obj(value))) {
      const v=str(value[k]);
      if(/^[A-Za-z0-9!#$%&'*+.^_~|-]+$/.test(k) &&
          !/^(host|connection|content-length|transfer-encoding|proxy-authorization|proxy-connection|upgrade|te|trailer)$/i.test(k) &&
          v.length<=16384&&!/[\r\n]/.test(v))out[k]=v;
    }
    return out;
  }
  function responseHeaders(response) {
    const out=Object.create(null), source=obj(response.headerValues||response.headers);
    for(const k of Object.keys(source)) {
      const values=Array.isArray(source[k])?source[k].map(str):[str(source[k])];
      const lower=k.toLowerCase(), canonical=lower.replace(/(^|-)[a-z]/g,m=>m.toUpperCase());
      out[k]=out[lower]=out[canonical]=values;
    }
    return out;
  }
  function structured(value) {
    if (value && typeof value==='object' && !Array.isArray(value)) return value;
    if (typeof value!=='string' || !value.trim().startsWith('{')) return null;
    try { return obj(JSON.parse(value)); } catch (_) { return null; }
  }
  function splitLink(value) {
    let raw = str(value).trim();
    const bundle=structured(raw);
    if(bundle && Array.isArray(bundle.urls)) return {url:raw,kind:'',code:'',force:true};
    const m = /@(lazyRule|rule)=/.exec(raw);
    let url = m ? raw.slice(0,m.index) : raw;
    const force = /#is(?:Video|Music)(?:=true)?#/i.test(url);
    url = url.replace(/#(?:isVideo(?:=true)?|isMusic(?:=true)?|noHistory|noRecordHistory|noRefresh|immersiveTheme|autoCache|noLoading)#/gi,'');
    return {url,kind:m ? m[1] : '',code:m ? raw.slice(m.index+m[0].length) : '',force};
  }
  function address(raw) {
    let url = str(raw), method = 'GET', encoding = 'UTF-8', hdr = {}, body;
    const h = /;\{([^{}]*)\}$/.exec(url);
    if (h) {
      for (const v of h[1].split('&&')) {
        const at = v.indexOf('@');
        if (at > 0) hdr[v.slice(0,at)] = v.slice(at+1).replace(/；；/g,';');
      }
      hdr = headers(hdr); url = url.slice(0,h.index);
    }
    const m = /;(get|post)(?:;([A-Za-z0-9_-]+))?$/i.exec(url);
    if (m) {method = m[1].toUpperCase(); encoding = m[2] || encoding; url = url.slice(0,m.index);}
    if (method === 'POST') {
      const q = url.indexOf('?');
      if (q >= 0) {
        body = url.slice(q+1); url = url.slice(0,q);
        const jsonBody = /(?:^|&)JsonBody=([\s\S]*)$/.exec(body);
        if (jsonBody) {body = jsonBody[1]; hdr['Content-Type']='application/json; charset=UTF-8';}
        else hdr['Content-Type']='application/x-www-form-urlencoded';
      }
    }
    const result = {url:url.replace(/？？/g,'?').replace(/＆＆/g,'&'),method,encoding,headers:hdr};
    if (body !== undefined) result.body = body;
    return result;
  }
  function pairs(rule) {
    const names = str(rule.class_name).split('&'), ids = str(rule.class_url).split('&'), out = [];
    for (let i=0; i<Math.min(names.length,ids.length,50); i++)
      if (names[i].trim() && ids[i].trim()) out.push({type_id:ids[i].trim(),type_name:names[i].trim()});
    return out;
  }
  function template(raw,page,category,word) {
    const pg = Math.max(1,Math.min(10000,Number(page)||1));
    let v = str(raw);
    const first = /\[firstPage=([^\]]+)\]/.exec(v);
    if (first) v = pg===1 ? first[1] : v.replace(first[0],'');
    v = v.replace(/fypage@([+-]\d+)@(?:\*(\d+)@)?/g,(_,add,mul)=>str((pg+Number(add))*(Number(mul)||1)));
    return v.replace(/fypage/g,str(pg)).replace(/fyclass|fyAll/g,()=>str(category))
      .replace(/fyarea|fyyear|fysort/g,'').replace(/\*\*|%%/g,()=>encodeURIComponent(str(word)));
  }
  function selectorFix(selector) {
    return str(selector).split('&&').map(s=>s.replace(/,(-?\d+)$/,':eq($1)')).join('&&');
  }
  function create(rule) {
    if (!rule || !str(rule.title)) error('缺少规则标题');
    const source = JSON.parse(JSON.stringify(rule)), root = str(source.url);
    const rootUrl = http(root) ? address(root).url : '';
    const homeOf = url => (str(url).match(/^https?:\/\/[^/?#]+/i) || [''])[0];
    const vars=Object.create(null), typedVars=Object.create(null);
    // Bound persistent and in-memory state to one imported source.
    const MAX_VALUE=64*1024;
    function checkedKey(key) {
      const k=str(key);
      if(!k||k.length>256||/[\r\n]/.test(k))error('存储键无效');
      return k;
    }
    function checkedValue(value) {
      const v=str(value);
      if(v.length>MAX_VALUE)error('单项存储内容过大');
      return v;
    }
    function getMem(store,key,fallback) {
      const k=checkedKey(key);
      return Object.prototype.hasOwnProperty.call(store,k)?store[k]:fallback;
    }
    function putMem(store,key,value) {
      const k=checkedKey(key);
      if(!Object.prototype.hasOwnProperty.call(store,k)&&Object.keys(store).length>=128)
        error('规则内存变量数量超过限制');
      store[k]=checkedValue(value);
    }
    function readTyped(raw,fallback) {
      if(!raw)return fallback;
      try{return JSON.parse(raw);}catch(_){return fallback;}
    }
    function writeTyped(value) {
      const encoded=JSON.stringify(value);
      if(encoded===undefined)error('无法保存此 JSON 值');
      return checkedValue(encoded);
    }
    let pages = source.pages;
    if (typeof pages === 'string') { try {pages=JSON.parse(pages);} catch (_) {pages=[];} }
    if (!Array.isArray(pages)) pages=[];
    pages = pages.filter(p=>p && typeof p==='object').slice(0,100);
    function absolute(value,ref) {
      const v = str(value).trim();
      if (!v) return '';
      if (/^(https?:\/\/|hiker:\/\/)/i.test(v)) return v;
      if (/^[a-z][a-z0-9+.-]*:/i.test(v)) return '';
      const base = http(ref) ? address(ref).url : rootUrl;
      return base ? g.joinUrl(base,v) : '';
    }
    function playbackBundle(value,ref) {
      const bundle=structured(value);
      if(!bundle||!Array.isArray(bundle.urls))return null;
      if(Number(bundle.parse)||Number(bundle.jx))error('外部解析器暂不支持');
      const entries=[],seen=new Set();
      const names=Array.isArray(bundle.names)?bundle.names:[];
      const perHeaders=Array.isArray(bundle.headers)?bundle.headers:[];
      for(let i=0;i<Math.min(bundle.urls.length,16);i++){
        if(typeof bundle.urls[i]!=='string')continue;
        const link=splitLink(bundle.urls[i]);
        if(link.kind||link.url.startsWith('{'))continue;
        const p=address(absolute(link.url,ref));
        if(!http(p.url)||/\.(?:html?|php|aspx?)(?:[?#]|$)/i.test(p.url))continue;
        const hdr=Object.assign({},headers(bundle.header),p.headers,headers(perHeaders[i]));
        const key=p.url+'\n'+JSON.stringify(hdr);
        if(seen.has(key))continue;seen.add(key);
        entries.push({name:safeTitle(names[i])||'画质 '+(i+1),url:p.url,headers:hdr});
      }
      if(!entries.length)error('多画质列表没有有效媒体地址');
      const result={parse:0,jx:0,url:entries};
      // Auxiliary media is shared across the variants; local/browser schemes are not exposed.
      const subtitle=absolute(str(bundle.subtitle),ref);
      const danmu=absolute(str(bundle.danmu),ref);
      if(http(subtitle))result.subtitles=[{name:'外挂字幕',url:subtitle}];
      if(http(danmu))result.danmu=danmu;
      return result;
    }
    function pageRecord(value) {
      let name = str(value).replace(/^hiker:\/\/page\//,'');
      const q = name.indexOf('?');
      if (q>=0) {
        const m = /(?:^|&)rule=([^&]+)/.exec(name.slice(q+1));
        if (m && decodeURIComponent(m[1])!==source.title) error('暂不支持跨小程序依赖');
        name=name.slice(0,q);
      }
      name=decodeURIComponent(name);
      const page=pages.find(p=>str(p.path)===name || str(p.name)===name);
      if (!page || typeof page.rule!=='string') error('未找到内置子页面 '+name);
      return page;
    }
    function scope(raw,mode,page,word,extra,depth,moduleCache=new Map()) {
      if (depth>MAX_DEPTH) error('子页面调用过深');
      const original=splitLink(raw).url;
      const parsedCurrent=address(original).url;
      const readParam=(key,fallback='')=>{
        const q=original.indexOf('?'); if(q<0)return fallback;
        for(const pair of original.slice(q+1).split('#')[0].split('&')){
          const i=pair.indexOf('=');
          if(i>=0&&decodeURIComponent(pair.slice(0,i))===key)
            return decodeURIComponent(pair.slice(i+1).replace(/\+/g,' ')).replace(/？？/g,'?').replace(/＆＆/g,'&');
        } return fallback;
      };
      const override=original.startsWith('hiker://page/') ? str(obj(extra).url||readParam('url')) : '';
      const current=http(override)?override:parsedCurrent;
      let rows=null, response, fetched=false;
      const env={
        MY_RULE:source,MY_URL:current,MY_PAGE:Number(page)||1,MY_TYPE:mode,MY_PARAMS:obj(extra),
        MY_HOME:homeOf(current)||homeOf(rootUrl),MY_CATE:str(obj(extra).category),KEY:str(word),input:current,
        getRule:()=>source,getUrl:()=>env.MY_URL,getHome:url=>homeOf(url||env.MY_URL)||homeOf(rootUrl),
        MOBILE_UA:'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36',
        PC_UA:'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0.0.0 Safari/537.36',
        log:g.log||(()=>{}),print:g.log||(()=>{}),
        pdfh:(html,selector)=>g.pdfh(str(html),selectorFix(selector)),
        pdfa:(html,selector)=>g.pdfa(str(html),selectorFix(selector)),
        pd:(html,selector,ref)=>absolute(g.pdfh(str(html),selectorFix(selector)),ref||env.MY_URL),
        getMyVar:(k,d='')=>getMem(vars,k,d),
        putMyVar:(k,v)=>putMem(vars,k,v),clearMyVar:k=>{delete vars[checkedKey(k)];},
        listMyVarKeys:()=>Object.keys(vars),
        getItem:(k,d='')=>{const v=g.local?g.local.get('hiker',checkedKey(k)):'';return v===''?d:v;},
        setItem:(k,v)=>{if(g.local)g.local.set('hiker',checkedKey(k),checkedValue(v));},
        clearItem:k=>{if(g.local)g.local.delete('hiker',checkedKey(k));},
        getPageTitle:()=>str(obj(extra).title||source.title),
        getParam:readParam,
        getResCode:()=>{
          if(!fetched||response.address!==env.MY_URL){
            response={address:env.MY_URL,body:request(env.MY_URL===parsedCurrent?raw:env.MY_URL)};
            fetched=true;
          }
          return response.body;
        },
        setResult:value=>{
          if(value&&Array.isArray(value.data))value=value.data;
          if(!Array.isArray(value))error('setResult 需要影视列表');
          rows=value.slice(0,MAX_ROWS);
        },
        setPageTitle:()=>{},setPagePicUrl:()=>{},showLoading:()=>{},hideLoading:()=>{},setLastChapterRule:()=>{},
        encodeStr:g.encodeStr,decodeStr:g.decodeStr,
        base64Encode:v=>g.btoa(unescape(encodeURIComponent(str(v)))),
        base64Decode:v=>decodeURIComponent(escape(g.atob(str(v))))
      };
      // Global-style variables are deliberately source-local, never shared with other plugins.
      env.getVar=env.getMyVar;env.putVar=env.putMyVar;env.clearVar=env.clearMyVar;
      const getTyped=(k,d)=>readTyped(getMem(typedVars,k,''),d);
      const putTyped=(k,v)=>putMem(typedVars,k,writeTyped(v));
      env.storage0={
        getMyVar:getTyped,putMyVar:putTyped,clearMyVar:k=>{delete typedVars[checkedKey(k)];},
        getVar:getTyped,putVar:putTyped,clearVar:k=>{delete typedVars[checkedKey(k)];},
        getItem:(k,d)=>readTyped(g.local?g.local.get('hiker-json',checkedKey(k)):'',d),
        setItem:(k,v)=>{if(g.local)g.local.set('hiker-json',checkedKey(k),writeTyped(v));},
        clearItem:k=>{if(g.local)g.local.delete('hiker-json',checkedKey(k));}
      };
      env.setHomeResult=env.setSearchResult=env.setResult;
      env.parseDomForHtml=env.pdfh;env.parseDomForArray=env.pdfa;env.parseDom=env.pd;
      function request(value,opts={}) {
        const v=splitLink(value).url;
        if(/^hiker:\/\/empty(?:[?#]|$)/.test(v))return '';
        if(v.startsWith('hiker://page/'))return JSON.stringify(pageRecord(v));
        const p=address(absolute(v,env.MY_URL));
        if(!http(p.url))error('仅支持 HTTP(S) 请求和内置子页面');
        const defaults=source.ua==='pc'?{'User-Agent':env.PC_UA}:source.ua==='mobile'?{'User-Agent':env.MOBILE_UA}:{};
        const supplied=requestHeaders(opts.headers);
        const combined=Object.create(null);
        for(const group of [defaults,p.headers,supplied])for(const k of Object.keys(group)){
          const old=Object.keys(combined).find(x=>x.toLowerCase()===k.toLowerCase());
          if(old)delete combined[old];
          combined[k]=group[k];
        }
        const options=Object.assign({},p,opts,{headers:combined});
        delete options.url;
        if(typeof options.redirect==='boolean')options.redirect=options.redirect?1:0;
        const contentType=Object.keys(combined).find(k=>k.toLowerCase()==='content-type');
        const charset=contentType&&/charset\s*=\s*([^;\s]+)/i.exec(combined[contentType]);
        if(charset&&!opts.encoding)options.encoding=charset[1].replace(/"/g,'');
        if(opts.withHeaders||opts.withStatusCode)options._mmHikerHeaders=true;
        const r=g.req(p.url,options);
        if(opts.withHeaders||opts.withStatusCode){
          const result={body:str(r.content),headers:responseHeaders(r)};
          if(opts.withStatusCode)result.statusCode=Number(r.code);
          return JSON.stringify(result);
        }
        if(Number(r.code)>=400)error('HTTP '+r.code);
        return str(r.content);
      }
      env.request=env.fetch=request;
      function post(value,options={}) {
        const opts=Object.assign({},options,{method:'POST'});
        if(opts.body&&typeof opts.body==='object'&&!Array.isArray(opts.body)){
          const h=requestHeaders(opts.headers);
          if(!Object.keys(h).some(k=>k.toLowerCase()==='content-type')){
            h['Content-Type']='application/x-www-form-urlencoded';
            opts.postType='form';
          }
          opts.headers=h;
        }
        return request(value,opts);
      }
      function pc(options={}) {
        const h=requestHeaders(options.headers);
        if(!Object.keys(h).some(k=>k.toLowerCase()==='user-agent'))h['User-Agent']=env.PC_UA;
        return Object.assign({},options,{headers:h});
      }
      env.post=post;env.fetchPC=(url,opts)=>request(url,pc(opts));
      env.postPC=(url,opts)=>post(url,pc(opts));
      env.batchFetch=env.bf=items=>{
        if(!Array.isArray(items)||items.length>16)error('单次批量请求最多 16 项');
        // Sequential under the existing operation deadline, avoiding extra TV worker threads.
        return items.map(x=>request(obj(x).url,obj(obj(x).options)));
      };
      function dollar(url,hdr) {
        const target=str(url);
        const action=(kind,fn,args)=>{
          let v=target; const h=headers(hdr);
          if(Object.keys(h).length)v+=';{'+Object.keys(h).map(k=>k+'@'+h[k].replace(/;/g,'；；')).join('&&')+'}';
          const callback='.js:'+dollar.toString(fn,...args);
          if(typeof hdr==='string'&&hdr.trim()){
            if(kind!=='lazyRule')error('暂不支持带选择器的多级跳转');
            return v+'@'+kind+'='+hdr.replace(/&&/g,'＆＆＆＆')+callback;
          }
          return v+'@'+kind+'='+callback;
        };
        return {rule:(fn,...args)=>action('rule',fn,args),lazyRule:(fn,...args)=>action('lazyRule',fn,args)};
      }
      dollar.toString=(fn,...args)=>{
        if(typeof fn!=='function')error('动态规则必须提供 JS 函数');
        return '('+Function.prototype.toString.call(fn)+')('+args.map(a=>JSON.stringify(a)||'null').join(',')+')';
      };
      dollar.exports={};dollar.hiker=env;
      dollar.require=(path,param)=>{
        const p=pageRecord(path),key=str(p.path||p.name);
        // Cache only within this operation: exported functions may close over MY_URL/MY_PAGE.
        if(moduleCache.has(key)&&moduleCache.get(key).loading)error('循环子页面依赖 '+key);
        if(param!==true&&moduleCache.has(key))return moduleCache.get(key).value;
        if(moduleCache.size>=64&&!moduleCache.has(key))error('子页面依赖过多');
        moduleCache.set(key,{loading:true});
        try{
          const child=scope(env.MY_URL,mode,page,word,extra,depth+1,moduleCache);
          child.env.$.importParam=param;
          child.run(p.rule,'');
          const exported=child.env.$.exports;
          moduleCache.set(key,{loading:false,value:exported});
          return exported;
        }catch(e){moduleCache.delete(key);throw e;}
      };
      env.$=dollar;env.require=path=>dollar.require(path);
      return {env,run(code,pre){
        const result=execute(env,(pre?js(pre)+'\n':'')+js(code));
        return {result,rows};
      }};
    }
    function value(env,html,selector) {
      if(!selector||selector==='*')return '';
      const at=selector.indexOf('.js:');
      if(at<0)return env.pdfh(html,selector);
      const previous=env.input;
      env.input=env.pdfh(html,selector.slice(0,at));
      try{return execute(env,selector.slice(at+4));}finally{env.input=previous;}
    }
    function list(raw,code,mode,page,word,extra) {
      if(!str(code).trim()||code==='*')return {rows:[],ref:raw};
      const s=scope(raw,mode,page,word,extra,0), pre=mode==='home'||mode==='search'?source.preRule:'';
      if(isJs(code)){
        const result=s.run(code,pre);
        const wrap=rows=>({rows,ref:s.env.MY_URL});
        if(result.rows!==null)return wrap(result.rows);
        if(Array.isArray(result.result))return wrap(result.result.slice(0,MAX_ROWS));
        if(result.result&&Array.isArray(result.result.data))return wrap(result.result.data.slice(0,MAX_ROWS));
        error('JS 未返回影视列表');
      }
      const stages=str(code).split('==>');
      if(stages.length>2||stages.length===2&&mode!=='detail')error('暂不支持此多级静态列表');
      if(pre)s.run(pre,'');
      const html=s.env.getResCode();
      function scan(stage,index,line) {
        const f=stage.replace(/fyIndex/g,String(index)).split(';');
        if(f.length<3)error('不支持的静态列表选择器');
        return s.env.pdfa(html,f[0]).slice(0,MAX_ROWS).map(row=>{
          const get=i=>value(s.env,row,f[i]);
          return mode==='search'?{title:get(1),url:get(2),desc:get(3),pic_url:get(5)}:
            {title:get(1),pic_url:get(2),desc:get(3),url:f[4]==='*'?raw:get(4),line};
        });
      }
      if(stages.length===1)return {rows:scan(stages[0],0,''),ref:s.env.MY_URL};
      // Resolve line tabs from the same document; never prefetch other detail pages.
      const groups=scan(stages[0],0,'');
      const out=[];
      for(let i=0;i<Math.min(groups.length,16)&&out.length<MAX_ROWS;i++){
        if(groups[i].url!==raw)continue;
        out.push(...scan(stages[1],i,plain(groups[i].title)||'线路 '+(i+1)).slice(0,MAX_ROWS-out.length));
      }
      return {rows:out,ref:s.env.MY_URL};
    }
    function resolveRow(raw,ref) {
      if(!raw||typeof raw!=='object')return null;
      const title=plain(raw.title||raw.vod_name);
      const rawTarget=raw.url||raw.vod_id;
      const target=typeof rawTarget==='object'?JSON.stringify(rawTarget):str(rawTarget);
      if(!title||!target||/^(input|scroll_button|line|blank_block)$/i.test(str(raw.col_type))||
          /^(toast:|javascript:|rule:|pics:|file:|intent:)/i.test(target))return null;
      const m=splitLink(target);
      if(m.url.startsWith('{')){
        const bundle=structured(m.url);
        if(!bundle||!Array.isArray(bundle.urls))return null;
        const valid=playbackBundle(bundle,ref);
        return {title,url:m.url,m,fixed:valid.url[0].url,base:ref,extra:obj(raw.extra)};
      }
      const fixed=absolute(m.url,ref);
      if(!fixed)return null;
      const url=fixed+(m.force?'#isVideo=true#':'')+(m.kind?'@'+m.kind+'='+m.code:'');
      return {title,url,m,fixed,extra:obj(raw.extra)};
    }
    function records(rows,ref,mode) {
      const out=[],seen=new Set(); let size=0;
      for(const raw of rows){
        const v=resolveRow(raw,ref);
        if(!v||v.fixed.startsWith('hiker://')&&!v.m.kind&&!v.fixed.startsWith('hiker://page/'))continue;
        const pic=absolute(str(raw.pic_url||raw.img||raw.vod_pic).split('@headers=')[0],ref);
        const desc=plain(raw.desc||raw.vod_remarks).slice(0,2000);
        const id=pack({url:v.url,title:v.title,pic: http(pic)?pic:'',desc,mode,base:v.base,extra:v.extra});
        if(seen.has(id))continue;seen.add(id);
        const row={vod_id:id,vod_name:v.title,vod_pic:http(pic)?pic:'',vod_remarks:desc};
        size+=JSON.stringify(row).length;
        if(size>MAX_RESULT_CHARS)break;
        out.push(row);
      }
      return out;
    }
    function episodes(rows,ref) {
      const lines=new Map(),seen=new Set(); let size=0;
      for(const raw of rows){
        const v=resolveRow(raw,ref);
        if(!v||v.m.kind==='rule'||!v.m.kind&&!v.m.force&&!media(address(v.fixed).url))continue;
        const id=pack({url:v.url,title:v.title,base:v.base,extra:v.extra});
        const line=safeTitle(raw.line||v.extra.line||'海阔')||'海阔';
        const key=line+'\n'+id;
        if(seen.has(key))continue;seen.add(key);
        size+=line.length+id.length+v.title.length;
        if(size>MAX_RESULT_CHARS)break;
        if(!lines.has(line))lines.set(line,[]);
        lines.get(line).push(safeTitle(v.title)+'$'+id);
      }
      return lines;
    }
    function listing(mode,page,category,word) {
      const raw=mode==='search'?str(source.search_url):root;
      const pg=Number(page)||1;
      if(!raw)return {list:[],page:pg,pagecount:pg};
      const ref=template(raw,pg,category,word);
      const result=list(ref,mode==='search'?source.searchFind:source.find_rule,mode,pg,word,{category});
      const entries=records(result.rows,result.ref,mode);
      return {list:entries,page:pg,pagecount:pg+(/fypage/.test(raw)&&entries.length?1:0)};
    }
    return {
      home(){const classes=pairs(source);if(!classes.length)classes.push({type_id:'home',type_name:'推荐'});
        return Object.assign({class:classes},listing('home',1,classes[0].type_id==='home'?'':classes[0].type_id,''));},
      homeVod(){const classes=pairs(source);return listing('home',1,classes.length?classes[0].type_id:'','');},
      category(id,page){return listing('home',page,id==='home'?'':id,'');},
      search(word,quick,page){return listing('search',page,'',word);},
      detail(id){
        const item=unpack(id), m=splitLink(item.url);
        let lines;
        if(m.kind==='lazyRule'||m.force||media(address(m.url).url)){
          lines=new Map([['海阔',['正片$'+pack({url:item.url,title:item.title,base:item.base,extra:obj(item.extra)})]]]);
        }else{
          let code=m.kind==='rule'?m.code:item.mode==='search'&&source.sdetail_find_rule&&source.sdetail_find_rule!=='*'?source.sdetail_find_rule:source.detail_find_rule;
          if(!m.kind&&m.url.startsWith('hiker://page/'))code=pageRecord(m.url).rule;
          if(!code||code==='*')error('缺少可执行的详情规则');
          const result=list(m.url,code,'detail',1,'',Object.assign({title:item.title},obj(item.extra)));
          lines=episodes(result.rows,result.ref);
        }
        if(!lines.size)error('未发现可识别选集；复杂页面或嗅探规则暂不支持');
        return {list:[{vod_id:id,vod_name:item.title,vod_pic:item.pic||'',vod_remarks:item.desc||'',vod_play_from:[...lines.keys()].join('$$$'),vod_play_url:[...lines.values()].map(eps=>eps.join('#')).join('$$$')}]};
      },
      play(flag,id){
        const item=unpack(id),m=splitLink(item.url);
        if(m.kind==='rule')error('二级页面不是播放链接');
        let result=m.url,ref=item.base||m.url;
        if(m.kind==='lazyRule'){
          const s=scope(m.url,'play',1,'',item.extra,0);
          result=isJs(m.code)?s.run(m.code,'').result:value(s.env,s.env.getResCode(),m.code.replace(/＆＆＆＆/g,'&&'));
          ref=s.env.MY_URL;
        }
        if(typeof result==='string'&&result.trim().startsWith('{')){
          try{result=JSON.parse(result);}catch(_){error('动态播放结果 JSON 无效');}
        }
        const bundle=playbackBundle(result,ref);
        if(bundle)return bundle;
        const v=splitLink(typeof result==='string'?result:obj(result).url);
        if(v.kind||obj(result).parse===1||obj(result).jx===1)error('嵌套解析、嗅探和外部解析器暂不支持');
        const p=address(absolute(v.url,ref));
        if(!http(p.url)||(!m.force&&!v.force&&!media(p.url)&&m.kind!=='lazyRule'))error('未得到 HTTP(S) 媒体地址');
        if(/\.(?:html?|php|aspx?)(?:[?#]|$)/i.test(p.url)&&!m.force&&!v.force)
          error('解析结果是网页，暂不支持嗅探');
        return {parse:0,jx:0,url:p.url,header:Object.assign({},p.headers,headers(obj(result).header||obj(result).headers))};
      }
    };
  }
  g.__movieCreateHikerSpider=create;
})(globalThis);
