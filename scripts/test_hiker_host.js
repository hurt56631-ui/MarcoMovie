'use strict';
const fs=require('node:fs');
const path=require('node:path');
function mockHost(){
  const calls=[];
  return {calls,
    joinUrl:(base,part)=>/^https?:\/\//.test(part)?part:(base.match(/^https?:\/\/[^/]+/)||['https://example.invalid'])[0]+(part.startsWith('/')?part:'/'+part),
    req:(url,opts)=>{calls.push({url,opts});return {code:200,content:'<li>fixture</li>',headers:{}};},
    pdfa:()=>['<li>fixture</li>'],
    pdfh:(_,sel)=>sel==='a&&Text'?'Synthetic video':sel==='a&&href'?'/movie.mp4':sel==='img&&src'?'/p.jpg':'',
    log:()=>{},local:{get:()=>'',set:()=>{},delete:()=>{}}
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
  return n;
})(make,mock);
console.log('PASS '+checks+' Hiker adapter checks');
