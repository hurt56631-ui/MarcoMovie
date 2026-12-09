'use strict';
const fs=require('node:fs');
const path=require('node:path');
function mockHost(){
  const calls=[],stored=new Map();
  return {calls,
    joinUrl:(base,part)=>/^https?:\/\//.test(part)?part:(base.match(/^https?:\/\/[^/]+/)||['https://example.invalid'])[0]+(part.startsWith('/')?part:'/'+part),
    req:(url,opts)=>{calls.push({url,opts});return {code:url.endsWith('/missing')?404:200,content:'<li>fixture</li>',
      headers:{'set-cookie':'a=1, b=2'},headerValues:{'Set-Cookie':['a=1; Expires=Wed, 01 Jan 2031 00:00:00 GMT','b=2']}};},
    pdfa:(_,sel)=>sel==='body&&.tabs&&li'?['tab1','tab2']:
      sel==='body&&.playlist:eq(0)&&li'?['line1']:sel==='body&&.playlist:eq(1)&&li'?['line2']:['<li>fixture</li>'],
    pdfh:(html,sel)=>sel==='a&&Text'?({tab1:'1080P',tab2:'4K',line1:'Episode 1',line2:'Episode 1'}[html]||'Synthetic video'):
      sel==='a&&href'?({line1:'/hd.mp4',line2:'/4k.mp4'}[html]||'/movie.mp4'):sel==='img&&src'?'/p.jpg':'',
    log:()=>{},local:{get:(s,k)=>stored.get(s+'\n'+k)||'',set:(s,k,v)=>stored.set(s+'\n'+k,v),delete:(s,k)=>stored.delete(s+'\n'+k)}
  };
}
const mock=mockHost();
const source=fs.readFileSync(path.join(__dirname,'../android-tv/src/main/assets/js-host/hiker.js'),'utf8');
const make=new Function('globalThis',source+'\nreturn globalThis.__movieCreateHikerSpider;')(mock);
const checks=(function(make,mock){
  let n=0;
  const check=(ok,msg)=>{if(!ok)throw new Error(msg);n++;};
  const rule={
    title:'Test',url:'https://example.invalid/catalog/fyclass/fypage',
    class_name:'Movies&Series',class_url:'m&s',search_url:'https://example.invalid/search?q=**&p=fypage',
    preRule:'var suffix=" title";',
    pages:JSON.stringify([{path:'utils',rule:'js:$.exports={name:"Demo"};'}]),
    find_rule:'js:var lib=$.require("hiker://page/utils");setResult([{title:lib.name+suffix,pic_url:"/cover.jpg",url:$("https://example.invalid/detail").rule(()=>{setResult([{title:"Episode 1",url:$("https://example.invalid/play").lazyRule((url)=>url,"https://example.invalid/movie.m3u8;{Referer@https://example.invalid/}")},{title:"Menu",url:"toast://hello"},{title:"Episode 2",url:"https://example.invalid/second.mp4"}]);})}]);',
    searchFind:'js:setSearchResult([{title:KEY+suffix,url:"https://example.invalid/direct.mp4"}]);'
  };
  const sp=make(rule),home=sp.home();
  check(home.class.length===2&&home.class[1].type_id==='s','categories');
  check(home.list.length===1&&home.list[0].vod_name==='Demo title','home/preRule/inline module');
  check(home.list[0].vod_pic==='https://example.invalid/cover.jpg','relative poster');
  check(sp.category('s',2).page===2,'pagination');
  const d=sp.detail(home.list[0].vod_id).list[0],eps=d.vod_play_url.split('#');
  check(eps.length===2,'episode filtering');
  const p=sp.play('海阔',eps[0].split('$')[1]);
  check(p.url==='https://example.invalid/movie.m3u8','lazy resolution');
  check(p.header.Referer==='https://example.invalid/','playback header');
  check(sp.play('海阔',eps[1].split('$')[1]).url.endsWith('second.mp4'),'direct playback');
  const s=sp.search('电影',false,3);
  check(s.list[0].vod_name==='电影 title','search keyword');
  const d2=sp.detail(s.list[0].vod_id).list[0];
  check(sp.play('海阔',d2.vod_play_url.split('$')[1]).url.endsWith('direct.mp4'),'direct search result');
  const st=make({title:'Static',url:'https://example.invalid/list',find_rule:'body&&li;a&&Text;img&&src;*;a&&href',
    search_url:'https://example.invalid/?q=**',searchFind:'body&&li;a&&Text;a&&href;*;*;img&&src'});
  check(st.home().list[0].vod_name==='Synthetic video','static home');
  check(st.search('a b',false,1).list[0].vod_pic==='https://example.invalid/p.jpg','static search');
  check(mock.calls.some(c=>c.url.includes('q=a%20b')),'URL encoding');
  const post=make({title:'Post',url:'https://example.invalid/',find_rule:'js:setResult([])',
    search_url:'https://example.invalid/search?q=**;post',searchFind:'js:getResCode();setResult([])'});
  post.search('test',false,1);
  check(mock.calls.some(c=>c.url==='https://example.invalid/search'&&c.opts.method==='POST'&&c.opts.body==='q=test'),'POST');
  const rejected=f=>{try{f();return false;}catch(_){return true;}};
  check(rejected(()=>make({title:'Blocked',url:'hiker://empty',find_rule:'js:request("file:///private/file");setResult([]);'}).home()),'reject files');
  check(rejected(()=>make({title:'Cross',url:'hiker://empty',find_rule:'js:$.require("hiker://page/utils?rule=Other");setResult([]);'}).home()),'reject cross-rule dependency');
  check(rejected(()=>sp.detail('not-a-hiker-id')),'reject invalid ID');
  const nested=make({title:'Nested',url:'https://example.invalid/list',
    find_rule:'js:setResult([{title:"Movie",url:"https://example.invalid/detail"}])',
    detail_find_rule:'body&&.tabs&&li;a&&Text;*;*;*==>body&&.playlist,fyIndex&&li;a&&Text;*;*;a&&href'});
  const nestedHome=nested.home(),before=mock.calls.length;
  const nd=nested.detail(nestedHome.list[0].vod_id).list[0];
  check(nd.vod_play_from==='1080P$$$4K','static multi-line selection');
  check(mock.calls.length-before===1,'nested playlists request one document');
  check(nested.play('4K',nd.vod_play_url.split('$$$')[1].split('$')[1]).url.endsWith('/4k.mp4'),'separate quality line');
  const enhanced=make({title:'Enhanced',url:'https://example.invalid/list',find_rule:
    'js:setResult([{title:"Movie",url:$("https://example.invalid/play","a&&href").lazyRule(()=>MY_HOME+input)}])'});
  const enhancedDetail=enhanced.detail(enhanced.home().list[0].vod_id).list[0];
  check(enhanced.play('海阔',enhancedDetail.vod_play_url.split('$')[1]).url==='https://example.invalid/movie.mp4','selector and lazy callback');
  const jsonPost=make({title:'JsonPost',url:'https://example.invalid/list',find_rule:'js:setResult([])',
    search_url:'https://example.invalid/search？？action=test?q=**&JsonBody={"word":"**"};POST',
    searchFind:'js:getResCode();setResult([])'});
  jsonPost.search('hello',false,1);
  check(mock.calls.some(c=>c.url==='https://example.invalid/search?action=test'&&c.opts.body==='{"word":"hello"}'&&c.opts.headers['Content-Type'].includes('json')),'POST query and JSON body');
  const detailPage=make({title:'Pages',url:'hiker://empty',find_rule:
    'js:setResult([{title:"Movie",url:"hiker://page/detail?url=https%3A%2F%2Fexample.invalid%2Fdetail&line=HD",extra:{name:"episode"}}])',
    pages:[{path:'detail',rule:'js:getResCode();setResult([{title:MY_PARAMS.name+" "+getParam("line"),url:MY_HOME+"/file.mp4"}])'}]});
  const pd=detailPage.detail(detailPage.home().list[0].vod_id).list[0];
  check(pd.vod_play_url.startsWith('episode HD$')&&detailPage.play('海阔',pd.vod_play_url.split('$')[1]).url.endsWith('/file.mp4'),'internal page parameters and effective URL');
  check(mock.calls.some(c=>c.url==='https://example.invalid/detail'),'internal page request target');
  const htmlLazy=make({title:'HTML',url:'https://example.invalid/',find_rule:'js:setResult([{title:"Movie",url:$("https://example.invalid/").lazyRule(()=>"https://example.invalid/watch.html")}])'});
  const htmlId=htmlLazy.detail(htmlLazy.home().list[0].vod_id).list[0].vod_play_url.split('$')[1];
  check(rejected(()=>htmlLazy.play('海阔',htmlId)),'webpage does not silently become direct media');
  const httpRule=make({title:'HTTP',url:'https://example.invalid/list',find_rule:
    'js:const a=JSON.parse(fetch(MY_HOME+"/missing",{withStatusCode:true,redirect:false,headers:{"X-Example":"demo"}}));const b=JSON.parse(fetchPC(MY_HOME+"/headers",{withHeaders:true}));post(MY_HOME+"/form",{body:{x:"a b"}});postPC(MY_HOME+"/json",{headers:{"Content-Type":"application/json; charset=GBK"},body:{x:1}});setResult([{title:a.statusCode+" "+b.headers["Set-Cookie"].length+" "+b.headers["set-cookie"][0],url:MY_HOME+"/file.mp4"}]);'});
  const httpResult=httpRule.home().list[0];
  check(httpResult.vod_name.includes('404 2 a=1; Expires=Wed,'),'response status and unflattened Set-Cookie values');
  check(mock.calls.some(c=>c.url.endsWith('/missing')&&c.opts.redirect===0&&c.opts.headers['X-Example']==='demo'),'custom request header and redirect=false');
  check(mock.calls.some(c=>c.url.endsWith('/headers')&&/Windows/.test(c.opts.headers['User-Agent'])&&c.opts._mmHikerHeaders),'desktop request and header mode');
  check(mock.calls.some(c=>c.url.endsWith('/form')&&c.opts.method==='POST'&&c.opts.postType==='form'),'post helper uses form encoding');
  check(mock.calls.some(c=>c.url.endsWith('/json')&&c.opts.encoding==='GBK'&&!c.opts.postType),'postPC honors JSON and charset');
  const store=make({title:'State',url:'https://example.invalid/list',find_rule:
    'js:storage0.putMyVar("obj",{n:3});storage0.setItem("pref",{q:7});putVar("session","ok");setResult([]);',
    search_url:'https://example.invalid/?q=**',searchFind:
    'js:const a=storage0.getMyVar("obj"),b=storage0.getItem("pref");setResult([{title:a.n+" "+b.q+" "+getVar("session"),url:MY_HOME+"/file.mp4"}]);'});
  store.home();
  check(store.search('x',false,1).list[0].vod_name==='3 7 ok','typed storage across operations');
  const other=make({title:'Other',url:'https://example.invalid/list',find_rule:
    'js:setResult([{title:String(storage0.getMyVar("obj","isolated")),url:MY_HOME+"/file.mp4"}]);'});
  check(other.home().list[0].vod_name==='isolated','memory storage isolated per rule');
  const mod=make({title:'Module',url:'https://example.invalid/list/fypage',pages:[
    {path:'helper',rule:'js:$.exports={page:()=>MY_PAGE,url:()=>MY_URL};'}],
    find_rule:'js:const a=$.require("helper"),b=$.require("helper");setResult([{title:a.page()+" "+String(a===b),url:a.url()+"/file.mp4"}]);'});
  check(mod.category('a',1).list[0].vod_name==='1 true'&&mod.category('a',2).list[0].vod_name==='2 true','module cache refreshed per operation');
  const cyclic=make({title:'Cycle',url:'https://example.invalid/list',pages:[{path:'loop',rule:'js:$.require("loop")'}],
    find_rule:'js:$.require("loop");setResult([]);'});
  check(rejected(()=>cyclic.home()),'detect circular internal modules');
  const relative=make({title:'Relative',url:'hiker://empty',find_rule:'js:MY_URL="https://example.invalid/new";setResult([{title:"Relative",pic_url:"/cover.jpg",url:"/file.mp4"}]);'});
  const rv=relative.home().list[0];
  check(rv.vod_pic==='https://example.invalid/cover.jpg','relative poster uses updated MY_URL');
  check(relative.play('海阔',relative.detail(rv.vod_id).list[0].vod_play_url.split('$')[1]).url==='https://example.invalid/file.mp4','relative playback uses updated MY_URL');
  const batches=make({title:'Batch',url:'https://example.invalid/list',find_rule:
    'js:const r=batchFetch([{url:MY_HOME+"/1"},{url:MY_HOME+"/2"}]);setResult([{title:String(r.length),url:MY_HOME+"/file.mp4"}]);'});
  check(batches.home().list[0].vod_name==='2','bounded batch requests preserve order');
  const excessive=make({title:'Excessive',url:'https://example.invalid/list',find_rule:'js:batchFetch(Array(17).fill({url:MY_HOME}));setResult([])'});
  check(rejected(()=>excessive.home()),'batch request limit');
  const multi=make({title:'Multi',url:'https://example.invalid/list',
    find_rule:'js:setResult([{title:"““Movie””",img:"/cover.jpg",url:JSON.stringify({urls:["/original.mkv","/hd.mp4","file:///private","/watch.html"],names:["原画","高清","Bad","Page"],headers:[{Cookie:"a=1"},{Referer:"https://example.invalid/"}],subtitle:"/zh.srt",danmu:"/comments.json"})}]);'});
  const mh=multi.home().list[0],md=multi.detail(mh.vod_id).list[0];
  check(mh.vod_name==='Movie'&&mh.vod_pic==='https://example.invalid/cover.jpg','Hiker img alias and title markup');
  const countBefore=mock.calls.length;
  const mp=multi.play('海阔',md.vod_play_url.split('$')[1]);
  check(mp.url.length===2&&mp.url[0].name==='原画'&&mp.url[1].name==='高清','structured media retains named qualities and rejects invalid protocols/pages');
  check(mp.url[0].url==='https://example.invalid/original.mkv'&&mp.url[1].url==='https://example.invalid/hd.mp4','relative variant URLs');
  check(mp.url[0].headers.Cookie==='a=1'&&!mp.url[1].headers.Cookie&&!mp.header&&mp.url[1].headers.Referer,'variant headers are separate');
  check(mp.subtitles[0].url==='https://example.invalid/zh.srt'&&mp.danmu==='https://example.invalid/comments.json','subtitle and danmaku mapping');
  check(mock.calls.length===countBefore,'no media prefetch during quality mapping');
  const mlazy=make({title:'LazyMulti',url:'https://example.invalid/list',find_rule:
    'js:setResult([{title:"Movie",url:$("https://example.invalid/play").lazyRule(()=>({urls:["https://example.invalid/4k.mp4","https://example.invalid/1080.mp4"],names:["4K","1080P"]}))}]);'});
  const mlid=mlazy.detail(mlazy.home().list[0].vod_id).list[0].vod_play_url.split('$')[1];
  check(mlazy.play('海阔',mlid).url[1].name==='1080P','lazy callback returns structured qualities');
  const menu=make({title:'Menu',url:'https://example.invalid/list',find_rule:
    'js:setResult([{title:"Search",col_type:"input",url:MY_HOME+"/search"},{title:"Movie",img:"/cover.jpg",url:MY_HOME+"/file.mp4"}]);'});
  check(menu.home().list.length===1,'ignore non-film input controls');
  return n;
})(make,mock);
console.log('PASS '+checks+' Hiker adapter checks');
