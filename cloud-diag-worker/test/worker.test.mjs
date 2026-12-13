import test from 'node:test'
import assert from 'node:assert/strict'
import {gzipSync} from 'node:zlib'
import worker from '../src/index.js'

const api = '/api/v1/reports'
const auth = {Authorization:'Bearer test-admin'}
const report = {app:{package:'com.mirearpet'}, user_note:'<script>alert(1)</script>',
  events:[{time:'12:34',tag:'Guard',message:'<img src=x>'}], counters:{screen_off:2}}
function setup(opts={}) {
  const records = new Map()
  const env = {ADMIN_TOKEN:'test-admin', DIAG_KV:{
    async list({prefix}) { return {keys:[...records.keys()].filter(k=>k.startsWith(prefix))} },
    async get(k) { return records.get(k)?.value ?? null },
    async put(k,value,options) { records.set(k,{value,options}) }
  }, ...opts}
  const call = (path,init) => worker.fetch(new Request('https://local'+path,init),env)
  const get = (path,headers) => call(path,{headers})
  const post = (data=report, gzip=false, headers={}) => {
    const raw = typeof data === 'string' ? data : JSON.stringify(data)
    return call(api,{method:'POST', body:gzip?gzipSync(raw):raw, headers:{
      'Content-Type':'application/json; charset=utf-8', 'CF-Connecting-IP':'192.0.2.1',
      ...(gzip?{'Content-Encoding':'gzip'}:{}), ...headers
    }})
  }
  return {get,post,records,env}
}

test('health and unknown route', async () => {
  const {get} = setup()
  assert.deepEqual(await (await get('/health')).json(),{ok:true,service:'xiaomi-rear-pet-diag'})
  assert.equal((await get('/missing')).status,404)
  assert.equal((await get('/viewer.js')).status,200)
})

for (const gzip of [false,true]) test(gzip?'gzip offline':'plain online',async () => {
  const {post,get,records} = setup()
  const data = gzip ? {...report,app:{package:'com.mirearpet.offline'}} : report
  const res = await post(data,gzip)
  assert.equal(res.status,201)
  const {code,ok,expires_in_days} = await res.json()
  assert.equal(ok,true)
  assert.match(code,/^RP-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{6}$/)
  assert.equal(expires_in_days,7)
  assert.equal(records.get(code).options.expirationTtl,604800)
  assert.deepEqual(await (await get(api+'/'+code,auth)).json(),data)
})

test('bad input and content type',async () => {
  const {post} = setup()
  for (const data of ['{','null',{}, {app:{package:'com.other'}}])
    assert.equal((await post(data)).status,400)
  assert.equal((await post('bad',false,{'Content-Encoding':'gzip'})).status,400)
  assert.equal((await post(report,false,{'Content-Type':'text/plain'})).status,415)
})

test('plain and inflated size limit', async () => {
  const {post} = setup()
  const body = JSON.stringify(report).padEnd(131072)
  assert.equal((await post(body)).status,201)
  for (const gzip of [true,false]) assert.equal((await post(body+' ',gzip)).status,413)
})

test('hourly per-IP limit',async () => {
  const {post} = setup({RATE_LIMIT_PER_HOUR:1})
  assert.equal((await post()).status,201)
  assert.equal((await post()).status,429)
  assert.equal((await post(report,false,{'CF-Connecting-IP':'192.0.2.2'})).status,201)
})

test('no anonymous or incorrect token reads, even with missing secret',async () => {
  const {post,get,env} = setup()
  const {code} = await (await post()).json()
  for (const path of [api+'/'+code,'/r/'+code]) {
    for (const headers of [undefined,{'X-Admin-Token':'wrong'}]) {
      const res = await get(path,headers)
      assert.equal(res.status,401)
      assert.doesNotMatch(await res.text(),/alert\(1\)|com.mirearpet/)
    }
  }
  delete env.ADMIN_TOKEN
  assert.equal((await get('/r/'+code,auth)).status,401)
})

test('HTML reader escapes report data and accepts admin header',async () => {
  const {post,get} = setup()
  const {code} = await (await post()).json()
  const res = await get('/r/'+code,{'X-Admin-Token':'test-admin'})
  assert.equal(res.status,200)
  assert.match(res.headers.get('cache-control'),/no-store/)
  const html = await res.text()
  assert.match(html,/screen_off/)
  assert.match(html,/&lt;img/)
  assert.doesNotMatch(html,/<script>alert|<img|test-admin/)
})

test('expired or missing',async () => {
  for (const prefix of ['/r/',api+'/'])
    assert.equal((await setup().get(prefix+'RP-234567',auth)).status,404)
})

test('collision retries',async () => {
  const {post,env} = setup()
  let calls = 0
  env.DIAG_KV.get = async () => ++calls === 1 ? 'occupied' : null
  assert.equal((await post()).status,201)
  assert.equal(calls,2)
})
