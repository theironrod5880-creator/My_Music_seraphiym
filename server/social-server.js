const http=require('http'),fs=require('fs'),crypto=require('crypto');
const PORT=process.env.PORT||8090, FILE=process.env.DATA_FILE||'./social-data.json';
let db={users:[],posts:[],tokens:{}}; try{db=JSON.parse(fs.readFileSync(FILE,'utf8'))}catch(e){}
function save(){fs.writeFileSync(FILE,JSON.stringify(db,null,2))}
function hash(pw,salt){return crypto.scryptSync(pw,salt,32).toString('hex')}
function send(res,code,obj){res.writeHead(code,{'Content-Type':'application/json','Access-Control-Allow-Origin':'*','Access-Control-Allow-Headers':'Content-Type,Authorization','Access-Control-Allow-Methods':'GET,POST,OPTIONS'});res.end(JSON.stringify(obj))}
function body(req){return new Promise(r=>{let d='';req.on('data',c=>d+=c);req.on('end',()=>{try{r(JSON.parse(d||'{}'))}catch(e){r({})}})})}
function auth(req){const t=(req.headers.authorization||'').replace('Bearer ','');return db.tokens[t]||null}
http.createServer(async(req,res)=>{
 if(req.method==='OPTIONS')return send(res,200,{ok:true});
 const url=new URL(req.url,'http://x');
 if(url.pathname==='/health')return send(res,200,{ok:true,users:db.users.length,posts:db.posts.length});
 if(url.pathname==='/register'&&req.method==='POST'){const b=await body(req);let h=(b.handle||'').trim();if(h&&!h.startsWith('@'))h='@'+h;if(!b.name||!h||!b.password||b.password.length<4)return send(res,400,{error:'name, handle, password required'});if(db.users.some(u=>u.handle===h))return send(res,409,{error:'handle exists'});const salt=crypto.randomBytes(8).toString('hex');db.users.push({name:b.name,handle:h,salt,hash:hash(b.password,salt),created:new Date().toISOString()});save();return send(res,200,{ok:true,handle:h})}
 if(url.pathname==='/login'&&req.method==='POST'){const b=await body(req);let h=(b.handle||'').trim();if(h&&!h.startsWith('@'))h='@'+h;const u=db.users.find(x=>x.handle===h);if(!u||u.hash!==hash(b.password||'',u.salt))return send(res,401,{error:'bad login'});const token=crypto.randomBytes(24).toString('hex');db.tokens[token]=h;save();return send(res,200,{ok:true,token,name:u.name,handle:h})}
 if(url.pathname==='/posts'&&req.method==='GET')return send(res,200,{posts:db.posts.slice().reverse()});
 if(url.pathname==='/posts'&&req.method==='POST'){const h=auth(req);if(!h)return send(res,401,{error:'login required'});const b=await body(req);const p={id:'p'+Date.now(),creator:h,title:b.title||'New post',text:b.text||'',tags:b.tags||'#Seraphiym',likes:0,views:1,comments:[],created:new Date().toISOString()};db.posts.push(p);save();return send(res,200,{ok:true,post:p})}
 if(url.pathname==='/like'&&req.method==='POST'){const h=auth(req);if(!h)return send(res,401,{error:'login required'});const b=await body(req);const p=db.posts.find(x=>x.id===b.id);if(p)p.likes++;save();return send(res,200,{ok:true})}
 if(url.pathname==='/comment'&&req.method==='POST'){const h=auth(req);if(!h)return send(res,401,{error:'login required'});const b=await body(req);const p=db.posts.find(x=>x.id===b.id);if(p)p.comments.push({by:h,text:b.text||''});save();return send(res,200,{ok:true})}
 return send(res,404,{error:'not found'});
}).listen(PORT,()=>console.log('Seraphiym social server on '+PORT));
