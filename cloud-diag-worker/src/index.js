const alphabet = '23456789ABCDEFGHJKMNPQRSTUVWXYZ'
const route = /^\/(r|api\/v1\/reports)\/(RP-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{6})$/
const headers = {
  'Cache-Control': 'private, no-store',
  'X-Content-Type-Options': 'nosniff',
  'Referrer-Policy': 'no-referrer',
  'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
}
const json = (value, status = 200) => Response.json(value, {status, headers})
const fail = (status, error) => json({ok:false, error}, status)
const html = (body, status = 200) => new Response(body, {
  status, headers: {...headers, 'Content-Type':'text/html; charset=utf-8'}
})

function code() {
  let id = 'RP-'
  while (id.length < 9) {
    const [byte] = crypto.getRandomValues(new Uint8Array(1))
    if (byte < 248) id += alphabet[byte % alphabet.length]
  }
  return id
}

async function allow(request, env) {
  const ip = request.headers.get('CF-Connecting-IP') || 'local'
  const hour = Math.floor(Date.now() / 3600000)
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(hour + '/' + ip))
  const prefix = 'limit:' + [...new Uint8Array(digest)].join('-')
  // Separate slots avoid multiple writes to the same KV key within one second.
  const used = await env.DIAG_KV.list({prefix, limit:Number(env.RATE_LIMIT_PER_HOUR || 15)})
  if (used.keys.length >= Number(env.RATE_LIMIT_PER_HOUR || 15)) return false
  await env.DIAG_KV.put(prefix + ':' + crypto.randomUUID(), '1', {expirationTtl:3600})
  return true
}

async function upload(request, env) {
  if (!/^application\/json(?:\s*;|$)/i.test(request.headers.get('Content-Type') || ''))
    return fail(415, 'expected_json')
  const encoding = (request.headers.get('Content-Encoding') || 'identity').toLowerCase()
  if (!['identity', 'gzip'].includes(encoding)) return fail(415, 'encoding')
  const limit = Number(env.MAX_BYTES || 131072)
  if (Number(request.headers.get('Content-Length')) > limit) return fail(413, 'too_large')
  if (!await allow(request, env)) return fail(429, 'rate_limit')
  let report, raw
  try {
    const stream = encoding === 'gzip' ? request.body.pipeThrough(new DecompressionStream('gzip')) : request.body
    const reader = stream.getReader()
    const bytes = new Uint8Array(limit)
    let offset = 0
    for (;;) {
      const {done, value} = await reader.read()
      if (done) break
      if (offset + value.length > limit) {
        reader.cancel().catch(() => {})
        return fail(413, 'too_large')
      }
      bytes.set(value, offset)
      offset += value.length
    }
    raw = new TextDecoder('utf-8', {fatal:true}).decode(bytes.subarray(0, offset))
    report = JSON.parse(raw)
  } catch { return fail(400, 'invalid_body') }
  if (!['com.mirearpet','com.mirearpet.offline'].includes(report?.app?.package))
    return fail(400, 'invalid_package')
  const ttl = Number(env.TTL_SECONDS || 604800)
  for (let i = 0; i < 8; i++) {
    const id = code()
    if (await env.DIAG_KV.get(id) !== null) continue
    await env.DIAG_KV.put(id, raw, {expirationTtl:ttl})
    return json({ok:true, code:id, expires_in_days:ttl / 86400}, 201)
  }
  return fail(503, 'retry')
}

const escapeHtml = value => String(value).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')
function page(id, report) {
  const head = `<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>背屏诊断 · ${id}</title>
<style>
body{background:#10161f;color:#e8f0ff;font:16px/1.65 system-ui;max-width:920px;margin:auto;padding:5vw;overflow-wrap:anywhere}
article,pre,input,button,b{background:#1b2839;border:0;border-radius:10px;padding:14px;color:inherit}
pre{white-space:pre-wrap}button{background:#83ecdc;color:#10202b;cursor:pointer}
b{display:inline-block;padding:4px 9px;margin:3px;font-size:14px}
section{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px}
p{border-left:3px solid #92a9ff;padding-left:12px} .Guard{border-color:#ffb570}.Pet,.KeepAlive{border-color:#69e7c7}
.Shell,.Diag{border-color:#d69cf6} small{color:#a5bad1}
</style><script src="/viewer.js" defer></script><h1>背屏诊断 · ${id}</h1>`
  if (!report) return head + '<form><input type="password" placeholder="管理员口令" required> <button>查看报告</button></form><p id="message"></p></html>'
  const show = value => escapeHtml(JSON.stringify(value, null, 2))
  const cards = ['app','device','status'].map(k => `<article>${k}<pre>${show(report[k])}</pre></article>`).join('')
  const badges = Object.entries(report.counters || {}).map(([k,v]) => `<b>${escapeHtml(k)} · ${show(v)}</b>`).join('')
  const events = (Array.isArray(report.events) ? report.events : []).map(e => {
    const tag = ['Screen','Display','Guard','KeepAlive','Shell','Pet','Diag'].includes(e?.tag) ? e.tag : 'Diag'
    return `<p class="${tag}"><small>${escapeHtml(e?.time)} ${escapeHtml(e?.elapsed)} · ${tag}</small><br>${escapeHtml(e?.message)}</p>`
  }).join('')
  return head + `<section>${cards}</section><p>${escapeHtml(report.user_note || '')}</p>
<h2>计数</h2>${badges}<h2>WakeLock</h2><pre>${show(report.wakelock)}</pre>
<h2>事件</h2>${events}<h2>快照</h2><pre>${escapeHtml(report.diag_snapshot || '')}</pre>
<button id="copy">复制原始 JSON</button><pre id="raw">${show(report)}</pre></html>`
}

const viewer = `
document.querySelector('form')?.addEventListener('submit', async event => {
  event.preventDefault()
  const input = document.querySelector('input')
  const message = document.querySelector('#message')
  try {
    const response = await fetch(location.pathname, {headers:{'X-Admin-Token':input.value}})
    input.value = ''
    if (!response.ok) {
      message.textContent = response.status === 404 ? '报告不存在或已过期' : '验证失败'
      return
    }
    const doc = new DOMParser().parseFromString(await response.text(), 'text/html')
    document.body.replaceChildren(...doc.body.childNodes)
  } catch { message.textContent = '连接失败' }
})
document.addEventListener('click', async event => {
  if (event.target.id !== 'copy') return
  try {
    await navigator.clipboard.writeText(document.querySelector('#raw').textContent)
    event.target.textContent = '已复制'
  } catch { event.target.textContent = '请手动复制下方内容' }
})`

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname
    const get = request.method === 'GET'
    if (get && path === '/health') return json({ok:true, service:'xiaomi-rear-pet-diag'})
    if (get && path === '/viewer.js') return new Response(viewer, {headers:{...headers,'Content-Type':'text/javascript'}})
    try {
      if (request.method === 'POST' && path === '/api/v1/reports') return await upload(request, env)
      const match = get && route.exec(path)
      if (!match) return fail(404, 'not_found')
      const [, type, id] = match
      const token = request.headers.get('X-Admin-Token') || request.headers.get('Authorization')?.match(/^Bearer (.+)$/i)?.[1]
      if (!env.ADMIN_TOKEN || token !== env.ADMIN_TOKEN)
        return type === 'r' ? html(page(id), 401) : fail(401, 'unauthorized')
      const raw = await env.DIAG_KV.get(id)
      if (!raw) return fail(404, 'not_found')
      const data = JSON.parse(raw)
      return type === 'r' ? html(page(id, data)) : json(data)
    } catch { return fail(503, 'service_unavailable') }
  }
}
