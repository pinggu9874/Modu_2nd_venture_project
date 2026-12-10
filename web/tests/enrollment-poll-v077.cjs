// Deterministic real-browser pointer-down / background refresh race. Synthetic mocks only.
const path=require('node:path'),fs=require('node:fs'),assert=require('node:assert/strict'),crypto=require('node:crypto')
const {pathToFileURL}=require('node:url'),web=path.resolve(__dirname,'..'),D=path.join(web,'.test-cache')
const {chromium}=require(path.join(web,'tests/node_modules/playwright')),QRCode=require(path.join(web,'node_modules/qrcode'))
const expected=process.argv[2];assert(['baseline','fixed'].includes(expected))
const id='11111111-1111-4111-8111-111111111111',token='SSJOIN1:'+id+':'+('A'.repeat(43))
const out=process.argv[3]||path.join(D,'public','enrollment-race77-'+expected+'-'+crypto.randomBytes(4).toString('hex')+'.json')
;(async()=>{
 const {createServer}=await import(pathToFileURL(path.join(web,'node_modules/vite/dist/node/index.js')).href)
 const server=await createServer({root:web,cacheDir:path.join(D,'runtime-private','race-vite-'+crypto.randomBytes(4).toString('hex')),server:{host:'127.0.0.1',port:0},logLevel:'error'});await server.listen()
 let browser,release,held=false,hold=false,posts=0;const result={expected,scope:'Real Vue plus Chromium pointer events; all APIs synthetic; no S21',checks:[]}
 try{
  browser=await chromium.launch({channel:'msedge'});const ctx=await browser.newContext(),p=await ctx.newPage();p.setDefaultTimeout(10000)
  await p.clock.install();let pending=[]
  await p.route('**/api/**',async route=>{
   const req=route.request(),url=new URL(req.url()),now=new Date().toISOString();let data
   if(req.method()==='POST'&&url.pathname.endsWith('/preview/'))data={event_id:id,event_name:'Synthetic race'}
   else if(req.method()==='POST'&&url.pathname.endsWith('/claim/')){posts++;pending=[{id,event_name:'Synthetic race',display_name:'합성 학생',status:'pending',expires_at:new Date(Date.now()+600000).toISOString(),verification_label:'synthetic'}];data={invitation:{id,status:'pending'}}}
   else if(url.pathname==='/api/enrollment/events/')data={results:[],truncated:false}
   else if(url.pathname==='/api/enrollment/mine/'){
    data={results:[...pending],server_time:now};if(hold){hold=false;held=true;await new Promise(r=>release=r)}
   }else data={results:[],server_time:now}
   await route.fulfill({contentType:'application/json',body:JSON.stringify(data)}).catch(()=>{})
  })
  const base=server.resolvedUrls.local[0];await p.goto(base+'tests/workflow-harness.html?component=enrollment');await p.waitForFunction(()=>window.ready)
  await p.getByTestId('qr-upload').waitFor();await p.getByRole('button',{name:'참가 새로고침',exact:true}).waitFor()
  const png=await QRCode.toBuffer(base+'#join='+encodeURIComponent(token))
  await p.getByTestId('qr-upload').setInputFiles({name:'synthetic.png',mimeType:'image/png',buffer:png})
  await p.getByText('참가할 행사 · Synthetic race',{exact:true}).waitFor();await p.getByRole('checkbox',{name:/본인 계정/}).check()
  const button=p.getByRole('button',{name:'참가 신청',exact:true});assert(await button.isEnabled())
  await button.scrollIntoViewIfNeeded();const box=await button.boundingBox();await p.mouse.move(box.x+box.width/2,box.y+box.height/2);await p.mouse.down()
  hold=true;await p.clock.runFor(4000)
  for(let n=0;n<50&&!held;n++)await new Promise(r=>setTimeout(r,20));assert(held,'background GET was not held')
  const disabled=await button.isDisabled();await p.mouse.up()
  await new Promise(r=>setTimeout(r,250));const beforeRelease=posts;release();release=null
  await new Promise(r=>setTimeout(r,250));await p.clock.runFor(50)
  result.checks.push({name:'background read between pointer down and up',button_disabled:disabled,claim_posts_before_read_release:beforeRelease,claim_posts_after_read_release:posts})
  if(expected==='baseline'){
   assert(disabled);assert.equal(posts,0);result.defect_reproduced=true;result.product_passed=false
  }else{
   assert(!disabled);assert.equal(posts,1)
   await p.getByText('교사 대면 승인 대기',{exact:true}).waitFor()
   assert.equal(await p.getByText('아직 신청한 참가 기록이 없습니다.',{exact:true}).count(),0)
   result.checks.push({name:'late pre-command snapshot cannot erase approved submission state',passed:true})
   assert.deepEqual(await p.evaluate(()=>window.ob.list(17)),[])
   result.checks.push({name:'raw QR claim token not persisted to workflow outbox',passed:true});result.product_passed=true
  }
  result.test_passed=true;result.success=expected==='fixed';if(result.success)for(const check of result.checks)check.pass=true
 }catch(e){result.test_passed=false;result.error=e.name+': '+e.message.slice(0,250);process.exitCode=1}
 finally{release?.();await browser?.close();await server.close();fs.writeFileSync(out,JSON.stringify(result,null,2),{flag:'wx'});console.log(JSON.stringify({report:out,...result}))}
})().catch(e=>{console.error(e.name+': '+e.message.slice(0,200));process.exitCode=1})
