const mc = require('minecraft-protocol');
const z = require('node:zlib');
const http = require('node:http');
const assert = require('node:assert/strict');
const IN = 'observable:channel-c2s', OUT = 'observable:channel-s2c';
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
function vi(n) {const a=[]; while(n>127){a.push((n&127)|128);n>>>=7;} return Buffer.from([...a,n]);}
function length(b) { return Buffer.concat([vi(b.length),b]); }
function cursor(buffer) {
 let i=0;
 return {
  number() { let n=0n,s=0n; for(;i<buffer.length && s<=63n;s+=7n) { const b=buffer[i++]; n|=BigInt(b&127)<<s; if(b<128)return n;} throw Error('bad varint'); },
  bytes(n) { const b=buffer.subarray(i,i+n); i+=n; assert.equal(b.length,n);return b; },
  field() { return this.bytes(Number(this.number())); }, done() { return i===buffer.length; },
 };
}
function fields(b) {
 const c=cursor(b), r=[];
 while(!c.done()){const k=Number(c.number()); let v;
  switch(k&7){case 0:v=c.number();break;case 1:v=c.bytes(8).readDoubleLE();break;case 2:v=c.field();break;default:throw Error('wire '+k);}
  r.push([k>>3,v]);
 }return r;
}
function all(b,n){return fields(b).filter(x=>x[0]===n).map(x=>x[1]);}
function request(client,name,body=Buffer.alloc(0),wrapped=true){
 const p=Buffer.concat([length(Buffer.from('observable.net.C2SPacket$'+name)),length(z.gzipSync(body))]);
 client.write('custom_payload',{channel:IN,data:wrapped?length(p):p});
}
function start(c,seconds,sample){request(c,'InitTPSProfile',Buffer.concat([Buffer.from([8]),vi(seconds),Buffer.from([16,+sample])]))}
function client(username,version) {
 const cl=mc.createClient({host:'127.0.0.1',port:Number(process.env.OBSERVABLE_TEST_PORT || 25589),username,version,auth:'offline'});
 const signals=[] , chat=[] , positions=[]; let parts=null, playing=false;
 cl.on('error', e=>console.error(username,e.message));
 cl.on('end', reason=>console.log(username,'disconnected',typeof reason==='string'?reason:''));
 cl.on('login',()=>{ playing=true; cl.write('custom_payload',{channel:'minecraft:register',data:Buffer.from(OUT)}); });
 cl.on('update_health',p=>{if(p.health<=0) cl.write('client_command',{actionId:'perform_respawn'});});
 cl.on('position',p=>{positions.push(p);cl.write('teleport_confirm',{teleportId:p.teleportId});});
 cl.on('system_chat',p=>{ chat.push(JSON.stringify(p.content));});
 cl.on('custom_payload',p=>{
  if(p.channel!==OUT)return;
  // Some translators preserve one extra byte-array layer. Decode the client codec envelope once.
  const c=cursor(p.data), frame=c.field(); assert(c.done());
  const marker=frame[0]; let body;
  if(marker===3)body=frame.subarray(1);
  else if(marker===0){parts=[frame.subarray(5)];assert(frame.readInt32BE(1)>1);return;}
  else if(marker===1){assert(parts);parts.push(frame.subarray(1));return;}
  else if(marker===2){assert(parts);parts.push(frame.subarray(1));body=Buffer.concat(parts);parts=null;}
  else throw Error('invalid framing '+marker);
  const x=cursor(body), type=x.field().toString().split('$').pop(), data=z.gunzipSync(x.field());assert(x.done());
  signals.push({type,data});console.log(username,type,data.length);
 });
 return {cl,signals,chat,positions,play:()=>playing};
}
async function until(test,label,timeout=14000) {
 for(let i=0;i<timeout;i+=50){const r=test();if(r)return r;await wait(50);}
 throw Error('Timeout: '+label);
}
function report(packet){
 const d=all(packet.data,1)[0], groups=kind=>all(d,kind).flatMap(g=>all(g,2));
 return {entities:groups(1),blocks:groups(2),trace:all(d,3)[0],ticks:Number(all(d,4)[0]),link:all(packet.data,2)[0]?.toString()};
}
const step = (s)=>console.log('PASS',s);
async function smoke() {
 const admin=client('ObsAdmin',process.env.OBSERVABLE_TEST_CLIENT || '1.21.4');
 try {
  await until(admin.play,'client joined',35000);
  await wait(1000);
  admin.cl.chat('/gamemode creative');
  admin.cl.chat('/tp @s 0 -59 0');
  admin.cl.chat('/setblock 1 -59 0 minecraft:hopper');
  admin.cl.chat('/summon minecraft:villager 2 -59 0 {NoAI:1b,PersistenceRequired:1b}');
  await until(()=>admin.chat.some(s=>s.includes('Summoned') || s.includes('commands.summon.success')),'spawn villager');
  request(admin.cl,'RequestAvailability');
  assert.equal((await until(()=>admin.signals.find(x=>x.type==='Availability'),'availability')).data[0],0);
  await wait(200);
  start(admin.cl,3,false);
  const result=report(await until(()=>admin.signals.find(x=>x.type==='ProfilingResult'),'timings report',20000));
  assert(result.ticks>0, 'report tick count');
  assert(result.entities.some(row=>all(row,3)[0].toString()==='minecraft:villager'), 'villager in report');
  assert(result.blocks.some(row=>all(row,3)[0].toString()==='minecraft:hopper'), 'hopper in report');
  const before=admin.positions.length;
  admin.cl.chat('/observable tp minecraft:overworld position 3 80 4');
  await until(()=>admin.positions.slice(before).some(p=>p.x===3&&p.y===80&&p.z===4),'position teleport');
  step('plugin availability, nonempty block and entity profile, and position teleport');
 } finally {
  admin.cl.end('emulator done');
 }
}

(async()=>{
 if(process.argv.includes('--smoke')) return smoke();
 const admin=client('ObsAdmin','1.21.4'), guest=client('ObsGuest','1.21.1');
 let mock;
 try {
  await until(()=>admin.play()&&guest.play(),'both clients joined',35000);
  await wait(1400);
  admin.cl.write('client_command',{actionId:'perform_respawn'});
  await wait(350);
  step('Minecraft 1.21.4 and 1.21.1 login');
  admin.cl.chat('/gamemode creative');
  admin.cl.chat('/tp @s 0 -59 0');
  admin.cl.chat('/setblock ~1 ~ ~ minecraft:air');
  await wait(100);
  admin.cl.chat('/setblock ~1 ~ ~ minecraft:hopper');
  admin.cl.chat('/summon minecraft:villager ~2 ~ ~ {PersistenceRequired:1b}');
  await until(()=>admin.chat.some(s=>s.includes('Changed the block') || s.includes('commands.setblock.success')),'spawn hopper');
  await until(()=>admin.chat.some(s=>s.includes('Summoned') || s.includes('commands.summon.success')),'spawn villager');
  for(const [c,wrapped] of [[admin,true],[guest,false]])request(c.cl,'RequestAvailability',Buffer.alloc(0),wrapped);
  assert.equal((await until(()=>guest.signals.find(x=>x.type==='Availability'),'guest eligibility')).data[0],1);
  assert.equal((await until(()=>admin.signals.find(x=>x.type==='Availability'),'admin eligibility')).data[0],0);
  step('raw and wrapped availability, denied versus allowed');
  await wait(150);start(guest.cl,1,false);
  await until(()=>guest.signals.filter(x=>x.type==='Availability').length===2,'deny profile');
  assert.equal(guest.signals.at(-1).data[0],1);
  admin.cl.chat('/observable allow ObsGuest');
  await until(()=>admin.chat.some(s=>s.includes('Allowed ObsGuest')),'allow command');
  await wait(170); request(guest.cl,'RequestAvailability');
  await until(()=>guest.signals.filter(x=>x.type==='Availability').length===3,'allowlist eligibility');
  assert.equal(guest.signals.at(-1).data[0],0);
  guest.cl.chat('/observable config'); await wait(220);
  assert(!guest.chat.some(s=>s.includes('ObservableBridge settings')));
  await wait(150);start(guest.cl,2,false);
  await until(()=>admin.signals.some(x=>x.type==='ProfilingStarted'),'observer start');
  await wait(150);start(admin.cl,1,false);
  await until(()=>admin.chat.some(s=>s.includes('A profile is already running')),'exclusive session');
  let result=report(await until(()=>guest.signals.find(x=>x.type==='ProfilingResult'),'timings report'));
  assert(result.ticks>0 && result.entities.length>0); assert(result.blocks.some(row=>all(row,3)[0].toString().includes('hopper'))); assert(!admin.signals.some(x=>x.type==='ProfilingResult'));
  assert(admin.signals.some(x=>x.type==='ProfilerInactive'));assert(!result.link);
  step('permissions, allowlist, exclusive session, entity report and observer reset');
  admin.cl.chat('/observable deny ObsGuest');
  await until(()=>admin.chat.some(s=>s.includes('Denied ObsGuest')),'deny command');
  await wait(170); request(guest.cl,'RequestAvailability');
  await until(()=>guest.signals.filter(x=>x.type==='Availability').length===4,'revoked eligibility');
  assert.equal(guest.signals.at(-1).data[0],1);
  let uploaded;
  mock=http.createServer((req,res)=>{
   const chunks=[];req.on('data',x=>chunks.push(x));req.on('end',()=>{
    assert.equal(req.method,'POST');assert.equal(req.headers['content-encoding'],'gzip');
    uploaded=JSON.parse(z.gunzipSync(Buffer.concat(chunks)));res.end('https://example.invalid/profile/test');
   });
  }).listen(0,'127.0.0.1');
  await new Promise(resolve=>mock.once('listening',resolve));
  admin.cl.chat('/observable set uploadURL http://127.0.0.1:'+mock.address().port+'/result');
  admin.cl.chat('/observable set maxResultEntries 5');
  admin.cl.chat('/observable set maxTrackedEntries 500');
  admin.cl.chat('/observable set traceInterval 1');
  admin.cl.chat('/observable config');
  await until(()=>admin.chat.some(s=>s.includes('maxTrackedEntries=500, maxResultEntries=5')),'config values');
  admin.cl.chat('/observable set maxResultEntries -1');
  await until(()=>admin.chat.some(s=>s.includes('Invalid value')),'invalid setting rejected');
  await wait(200);start(admin.cl,4,true);
  result=report(await until(()=>admin.signals.find(x=>x.type==='ProfilingResult'),'sampled profile',22000));
  assert.equal(result.link,'https://example.invalid/profile/test');
  assert(uploaded.data.ticks>0&&result.entities.length+result.blocks.length<=5);
  assert(result.trace && Number(all(result.trace,4)[0])>0);
  assert(!JSON.stringify(uploaded.diagnostics).includes('-Xmx'));
  step('sampling, result limit, GZIP JSON upload to local mock, returned link and redaction');
  admin.cl.chat('/observable set uploadURL off');
  admin.cl.chat('/observable reset'); admin.cl.chat('/observable reload');
  await until(()=>admin.chat.some(s=>s.includes('configuration reloaded')),'reload command');
  admin.cl.chat('/observable run 1');
  const next=await until(()=>admin.signals.filter(x=>x.type==='ProfilingResult').length>=2,'command-started profile');
  assert(next);
  const old=admin.positions.length;
  admin.cl.chat('/observable tp minecraft:overworld position 3 80 4');
  const dest=await until(()=>admin.positions.slice(old).find(p=>p.x===3&&p.y===80&&p.z===4),'position teleport');
  assert(dest);
  const other=report(admin.signals.filter(x=>x.type==='ProfilingResult')[0]).entities.find(row=>Number(all(row,1)[0])>2);
  assert(other);
  admin.cl.chat('/observable tp minecraft:overworld entity '+Number(all(other,1)[0]));
  await until(()=>admin.chat.some(s=>s.includes('Teleported to entity')),'entity teleport');
  step('reset, reload, run command, position and entity teleport');
  const adminTeleportCount=admin.positions.length;
  for (const [command, label] of [
    ['/observable tp invalid:world position 0 64 0', 'Unknown or unloaded dimension'],
    ['/observable tp minecraft:overworld position NaN 64 0', 'Coordinates must be finite'],
    ['/observable tp minecraft:overworld position 0 400 0', 'outside this dimension'],
    ['/observable tp minecraft:overworld entity -1', 'Entity id must be a non-negative'],
    ['/observable tp minecraft:overworld entity 2147483647', 'was not found'],
  ]) {
    admin.cl.chat(command);
    await until(()=>admin.chat.some(message=>message.includes(label)),label);
  }
  assert.equal(admin.positions.length,adminTeleportCount);
  admin.cl.chat('/observable allow ObsGuest');
  await until(()=>admin.chat.filter(s=>s.includes('Allowed ObsGuest')).length>=2,'guest allowed to profile again');
  const guestTeleportCount=guest.positions.length;
  const guestMessages=guest.chat.length;
  guest.cl.chat('/observable tp minecraft:overworld position 3 80 4');
  await until(()=>guest.chat.length>guestMessages,'guest denied teleport');
  assert.equal(guest.positions.length,guestTeleportCount);
  assert(!guest.chat.slice(guestMessages).some(message=>message.includes('Teleported to')));
  step('teleport validates dimension, coordinates and entity; profile access does not grant teleport');
  // Disconnect the active owner. The next observer receives inactive without private data.
  await wait(170);start(admin.cl,10,false);
  await until(()=>admin.signals.filter(x=>x.type==='ProfilingStarted').length>=4,'start before disconnect');
  const previous=guest.signals.filter(x=>x.type==='ProfilerInactive').length;
  admin.cl.end('emulator done');
  await until(()=>guest.signals.filter(x=>x.type==='ProfilerInactive').length>previous,'owner disconnect resets clients');
  step('disconnect cancellation');
 } finally {
  admin.cl.end('emulator done');guest.cl.end('emulator done');mock?.close();
 }
})().then(()=>process.exit(0),err=>{console.error(err);process.exit(1);});
