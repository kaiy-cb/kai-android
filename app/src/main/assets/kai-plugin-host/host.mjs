// KAI 本地代码插件宿主（DSH 风格 Node 插件 MVP）
//
// 运行位置：手机内置 Linux（PRoot Ubuntu）里，由 App 启动；插件代码只在这里运行，
// 不进入 APK 主进程。宿主通过 127.0.0.1 HTTP + 随机 token 暴露插件注册的工具，
// App 侧只做 JSON-RPC 调用（见 CodePluginHost.kt）。
//
// 插件包格式（MVP）：
//   <plugin-dir>/package.json   { name, version, main, type? }
//   <plugin-dir>/index.js       export const name/version; export async function apply(ctx, config)
//
// ctx API（apiVersion=1，工具/提示词子集）：
//   ctx.apiVersion            1
//   ctx.plugin.name/version
//   ctx.logger.info/warn/error
//   ctx.tools.register({ name, description, parameters(JSON schema), execute(args)=>string|object })
//   ctx.prompt.append(text)   注入系统提示词的领域片段（≤4000 字）
//   config                    插件安装时保存在 plugin 目录 settings.json（可选）
//
// 安全边界：插件能访问 rootfs 与网络；不绑定 /sdcard、/storage、/data/local/tmp 与 App 私有目录
// （启动参数由 App 控制）。宿主不把插件异常抛给 App 进程，只返回错误字符串。

import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { createRequire } from 'node:module'

const args = process.argv.slice(2)
function arg(name, fallback = '') {
  const i = args.indexOf('--' + name)
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback
}

const pluginRoot = arg('dir', '')
const onlyArg = arg('only', '').trim()
const only = onlyArg ? new Set(onlyArg.split(',').map((x) => x.trim()).filter(Boolean)) : null
const port = parseInt(arg('port', '19001'), 10)
const token = arg('token', '')
if (!pluginRoot || !token) {
  console.error('KAI_PLUGIN_HOST: missing --dir/--token')
  process.exit(2)
}

const apiVersion = 1
const plugins = new Map() // id -> { id, name, version, prompt, tools: Map<name,{def,execute}> }
const toolIndex = new Map() // "id:name" -> { pluginId, def, execute }

function log(...a) {
  try { console.log('[plugin-host]', ...a) } catch {}
}

function validateName(name) {
  return typeof name === 'string' && /^[a-z0-9][a-z0-9._-]{1,63}$/.test(name)
}

function loadPlugin(dir) {
  const pkgPath = path.join(dir, 'package.json')
  if (!fs.existsSync(pkgPath)) throw new Error('missing package.json')
  let pkg
  try { pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8')) } catch (e) { throw new Error('package.json invalid: ' + e.message) }
  const id = String(pkg.name || path.basename(dir)).trim()
  if (!validateName(id)) throw new Error('invalid plugin name: ' + id)
  if (!fs.existsSync(path.join(dir, pkg.main || 'index.js'))) throw new Error('missing entry: ' + (pkg.main || 'index.js'))
  return { id, dir, pkg }
}

async function loadAll() {
  if (!fs.existsSync(pluginRoot)) return
  let dirs = []
  try {
    dirs = fs.readdirSync(pluginRoot, { withFileTypes: true })
      .filter((d) => d.isDirectory())
      .map((d) => path.join(pluginRoot, d.name))
  } catch (e) { log('readdir failed', e.message) }
  for (const dir of dirs) {
    try {
      const { id, pkg } = loadPlugin(dir)
      if (only && !only.has(id)) continue
      const entry = path.resolve(dir, pkg.main || 'index.js')
      const mod = await import(pathToFileURL(entry).href)
      const plugin = mod.default || mod
      if (typeof plugin.apply !== 'function') throw new Error('entry must export apply(ctx)')
      const state = { id, name: String(plugin.name || pkg.name || id), version: String(plugin.version || pkg.version || '1'), prompt: '', tools: new Map() }
      let config = {}
      try { config = JSON.parse(fs.readFileSync(path.join(dir, 'settings.json'), 'utf8')) } catch (e) {}
      const ctx = {
        apiVersion,
        plugin: { id, name: state.name, version: state.version },
        logger: { info: (...a) => log(id + ':', ...a), warn: (...a) => log(id + ' warn:', ...a), error: (...a) => log(id + ' error:', ...a) },
        tools: {
          register(def) {
            if (!def || typeof def !== 'object') throw new Error('tool definition required')
            const name = String(def.name || '').trim()
            if (!validateName(name)) throw new Error('invalid tool name: ' + name)
            if (typeof def.execute !== 'function') throw new Error('tool execute must be function')
            if (state.tools.has(name)) throw new Error('duplicate tool: ' + name)
            const parameters = def.parameters && typeof def.parameters === 'object' ? def.parameters : { type: 'object', properties: {} }
            const tool = { def: { name, description: String(def.description || '').slice(0, 500), parameters }, execute: def.execute }
            state.tools.set(name, tool)
            toolIndex.set(id + ':' + name, { pluginId: id, ...tool })
          },
        },
        prompt: {
          append(text) {
            const s = String(text || '').trim()
            if (s) state.prompt = (state.prompt + '\n' + s).slice(0, 4000)
          },
        },
      }
      await plugin.apply(ctx, config)
      plugins.set(id, state)
      log('loaded', id, 'tools=', state.tools.size)
    } catch (e) {
      log('load failed', dir, e && e.stack ? e.stack : e)
    }
  }
}

function send(res, status, obj) {
  const body = JSON.stringify(obj)
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(body) })
  res.end(body)
}

function ready() {
  return { ok: true, apiVersion, plugins: [...plugins.values()].map((p) => ({ id: p.id, name: p.name, version: p.version, prompt: p.prompt, tools: [...p.tools.values()].map((t) => ({ name: t.def.name, description: t.def.description, parameters: t.def.parameters })) })) }
}

const server = http.createServer((req, res) => {
  try {
    if (req.headers['x-kai-plugin-host-token'] !== token) return send(res, 403, { error: 'forbidden' })
    const url = new URL(req.url || '/', 'http://127.0.0.1')
    if (req.method === 'GET' && url.pathname === '/health') return send(res, 200, ready())
    if (req.method === 'POST' && url.pathname === '/shutdown') {
      send(res, 200, { ok: true })
      setTimeout(() => process.exit(0), 50)
      return
    }
    if (req.method === 'POST' && url.pathname === '/tool') {
      let body = ''
      req.on('data', (c) => { body += c; if (body.length > 2 * 1024 * 1024) req.destroy() })
      req.on('end', async () => {
        let payload
        try { payload = JSON.parse(body) } catch (e) { return send(res, 400, { error: 'bad json' }) }
        const key = String(payload.tool || '')
        const entry = toolIndex.get(key)
        if (!entry) return send(res, 404, { error: 'unknown tool' })
        const t = setTimeout(() => { try { res.destroy() } catch {} }, 60_000)
        try {
          const out = await entry.execute(payload.args || {})
          const text = typeof out === 'string' ? out : JSON.stringify(out)
          send(res, 200, { ok: true, result: String(text).slice(0, 200_000) })
        } catch (e) {
          send(res, 500, { ok: false, error: String((e && e.message) || e).slice(0, 500) })
        } finally { clearTimeout(t) }
      })
      return
    }
    return send(res, 404, { error: 'not found' })
  } catch (e) {
    try { send(res, 500, { error: String(e && e.message || e) }) } catch {}
  }
})

await loadAll()
server.listen(port, '127.0.0.1', () => log('listening on', port, 'plugins=', plugins.size))
