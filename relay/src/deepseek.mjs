// DeepSeek 通道 —— 官方 API 版。
//
// 2026-11 替换背景：旧版是抓 chat.deepseek.com 网页版（要网页令牌 + PoW 签名 +
// 解析 JSON-Patch 事件流），脆弱且随时被上游改挂。DeepSeek 已正式开放应用 API，
// 直接走 https://api.deepseek.com 更稳，且白送了三个新能力：
//
//   POST /v1/tools/search   联网搜索（返回带 title/url/summary 的结果数组）
//   POST /v1/tools/fetch    读任意 URL 的正文
//   POST /v1/files          文件上传
//
// 对外接口（给手表）保持不变：/api/ds/status、/new、/send、/stop。
// 新增 /api/ds/search、/api/ds/fetch 两个直通口。
//
// 会话由本地维护：官方 API 无状态，messages 数组存在 state 文件里。

import { readFileSync, writeFileSync, existsSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'

const API_BASE = 'https://api.deepseek.com'
const API_MODELS = ['deepseek-flash', 'deepseek-v4-pro']
const MODEL_LABELS = {
  'deepseek-flash': 'DeepSeek-V4.1-Flash',
  'deepseek-v4-pro': 'DeepSeek-V4-Pro',
}

const safeStr = (v) => (typeof v === 'string' ? v : '')

function json(res, status, payload) {
  const body = JSON.stringify(payload)
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
  })
  res.end(body)
}

function readBody(req, limit = 1024 * 1024) {
  return new Promise((resolve) => {
    const chunks = []
    let size = 0
    req.on('data', (d) => { size += d.length; if (size <= limit) chunks.push(d) })
    req.on('end', () => {
      if (size === 0) return resolve({})
      try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))) } catch { resolve(null) }
    })
    req.on('error', () => resolve(null))
  })
}

export class DeepSeekChannel {
  constructor(stateFile, log) {
    this.stateFile = stateFile
    this.log = log ?? (() => {})
    this.apiKey = undefined
    this.chats = new Map()      // chatId -> { messages: [...], title, createdAt }
    this.streams = new Map()    // chatId -> AbortController
    this.restore()
  }

  restore() {
    try {
      if (existsSync(this.stateFile)) {
        const data = JSON.parse(readFileSync(this.stateFile, 'utf8'))
        this.apiKey = safeStr(data.apiKey) || undefined
        for (const [id, chat] of Object.entries(data.chats ?? {})) {
          this.chats.set(id, chat)
        }
      }
    } catch (error) {
      this.log('恢复 DeepSeek 状态失败：' + String(error?.message ?? error))
    }
    // 状态文件里没有 key 时，退回读 DSH 的凭据文件 / 环境变量
    if (this.apiKey === undefined) this.apiKey = this.keyFromCredentials()
  }

  /**
   * 从 DSH 凭据里取 DeepSeek API Key。
   *
   * 优先环境变量（部署脚本可直接注入），其次 .credentials.yaml 的 refs.DEEPSEEK_API_KEY。
   * 只做最小解析：不为一个键值去引 yaml 依赖。
   */
  keyFromCredentials() {
    const fromEnv = safeStr(process.env.DEEPSEEK_API_KEY).trim()
    if (fromEnv !== '') return fromEnv
    const home = process.env.DSH_HOME ?? ''
    const paths = [
      home === '' ? '' : join(home, '.credentials.yaml'),
      join(process.env.HOME ?? '', '.credentials.yaml'),
    ].filter((p) => p !== '')
    for (const path of paths) {
      try {
        if (!existsSync(path)) continue
        const text = readFileSync(path, 'utf8')
        const match = /DEEPSEEK_API_KEY\s*:\s*["']?(sk-[A-Za-z0-9]+)["']?/.exec(text)
        if (match !== null) return match[1]
      } catch { /* 继续试下一个 */ }
    }
    return undefined
  }

  save() {
    try {
      mkdirSync(join(this.stateFile, '..'), { recursive: true })
      const chats = {}
      for (const [id, chat] of this.chats) chats[id] = chat
      writeFileSync(
        this.stateFile,
        JSON.stringify({ apiKey: this.apiKey, chats }, null, 2),
        { mode: 0o600 },
      )
    } catch (error) {
      this.log('保存 DeepSeek 状态失败：' + String(error?.message ?? error))
    }
  }

  headers() {
    return {
      authorization: 'Bearer ' + this.apiKey,
      'content-type': 'application/json',
    }
  }

  /** 官方 API 调用（非流式）。 */
  async api(path, options = {}) {
    if (this.apiKey === undefined) throw new Error('还没配置 DeepSeek API Key')
    const response = await fetch(API_BASE + path, {
      method: options.method ?? 'GET',
      headers: this.headers(),
      body: options.body,
      signal: options.signal,
    })
    if (!response.ok) {
      const text = await response.text().catch(() => '')
      throw new Error('上游 HTTP ' + response.status + (text === '' ? '' : '：' + text.slice(0, 160)))
    }
    return response.json()
  }

  status() {
    return {
      ok: true,
      loggedIn: this.apiKey !== undefined,
      nickname: '',
      models: API_MODELS.map((id) => ({ id, name: MODEL_LABELS[id] ?? id })),
    }
  }

  newChatId() {
    return globalThis.crypto?.randomUUID?.() ?? String(Date.now()) + '-' + Math.random().toString(16).slice(2)
  }

  async handle(req, res, path, method) {
    try {
      await this.route(req, res, path, method)
    } catch (error) {
      if (!res.headersSent) json(res, 200, { ok: false, error: String(error?.message ?? error) })
      else if (!res.writableEnded) {
        res.write('data: ' + JSON.stringify({ type: 'error', message: String(error?.message ?? error) }) + '\n\n')
        res.end()
      }
    }
  }

  async route(req, res, path, method) {
    // ---------- 状态 ----------
    if (path === '/api/ds/status' && method === 'GET') {
      json(res, 200, this.status())
      return
    }

    // ---------- 配置 API Key ----------
    if (path === '/api/ds/token' && method === 'POST') {
      const body = await readBody(req)
      const key = safeStr(body?.token).trim()
      if (key === '') { json(res, 200, { ok: false, error: '请先粘贴 API Key' }); return }
      const previous = this.apiKey
      this.apiKey = key
      try {
        const data = await this.api('/v1/models')
        const count = Array.isArray(data?.data) ? data.data.length : 0
        this.save()
        json(res, 200, { ok: true, loggedIn: true, nickname: '', modelCount: count })
      } catch (error) {
        this.apiKey = previous
        json(res, 200, { ok: false, error: 'Key 无效：' + String(error?.message ?? error) })
      }
      return
    }

    if (path === '/api/ds/logout' && method === 'POST') {
      this.apiKey = undefined
      this.save()
      json(res, 200, { ok: true })
      return
    }

    // ---------- 新建会话 ----------
    if (path === '/api/ds/new' && method === 'POST') {
      const chatId = this.newChatId()
      this.chats.set(chatId, { messages: [], title: '', createdAt: Date.now() })
      this.save()
      json(res, 200, { ok: true, chatId })
      return
    }

    // ---------- 删除会话 ----------
    if (path === '/api/ds/delete' && method === 'POST') {
      const body = await readBody(req)
      const chatId = safeStr(body?.chatId)
      if (chatId !== '') { this.chats.delete(chatId); this.save() }
      json(res, 200, { ok: true })
      return
    }

    // ---------- 停止 ----------
    if (path === '/api/ds/stop' && method === 'POST') {
      const body = await readBody(req)
      const chatId = safeStr(body?.chatId)
      const controller = this.streams.get(chatId)
      if (controller !== undefined) controller.abort()
      json(res, 200, { ok: true })
      return
    }

    // ---------- 联网搜索（直通 /v1/tools/search）----------
    if (path === '/api/ds/search' && method === 'POST') {
      const body = await readBody(req)
      const query = safeStr(body?.query).trim()
      if (query === '') { json(res, 200, { ok: false, error: '缺少 query' }); return }
      try {
        const data = await this.api('/v1/tools/search', {
          method: 'POST',
          body: JSON.stringify({ query }),
        })
        json(res, 200, { ok: true, query, results: data?.results ?? [] })
      } catch (error) {
        json(res, 200, { ok: false, error: String(error?.message ?? error) })
      }
      return
    }

    // ---------- 读 URL（直通 /v1/tools/fetch）----------
    if (path === '/api/ds/fetch' && method === 'POST') {
      const body = await readBody(req)
      const url = safeStr(body?.url).trim()
      if (url === '') { json(res, 200, { ok: false, error: '缺少 url' }); return }
      try {
        const data = await this.api('/v1/tools/fetch', {
          method: 'POST',
          body: JSON.stringify({ url }),
        })
        json(res, 200, { ok: true, url, content: safeStr(data?.content) })
      } catch (error) {
        json(res, 200, { ok: false, error: String(error?.message ?? error) })
      }
      return
    }

    // ---------- 主对话（SSE 流式）----------
    if (path === '/api/ds/send' && method === 'POST') {
      const body = await readBody(req)
      const chatId = safeStr(body?.chatId)
      const text = safeStr(body?.text)
      if (chatId === '' || text.trim() === '') throw new Error('缺少 chatId 或 text')

      const chat = this.chats.get(chatId) ?? { messages: [], title: '', createdAt: Date.now() }
      this.chats.set(chatId, chat)

      const thinking = body?.thinking === true
      const search = body?.search !== false   // 默认开搜索
      const model = API_MODELS.includes(safeStr(body?.model)) ? safeStr(body.model) : API_MODELS[0]

      const controller = new AbortController()
      this.streams.set(chatId, controller)
      res.writeHead(200, {
        'content-type': 'text/event-stream; charset=utf-8',
        'cache-control': 'no-store',
        'connection': 'keep-alive',
      })
      const write = (frame) => {
        if (!res.writableEnded) {
          try { res.write('data: ' + JSON.stringify(frame) + '\n\n') } catch { /* ignore */ }
        }
      }
      const beat = setInterval(() => {
        if (!res.writableEnded) { try { res.write(': ping\n\n') } catch { /* ignore */ } }
      }, 15000)
      beat.unref?.()

      try {
        // 联网搜索：先搜，再把结果作为上下文注入（官方 chat API 不内置搜索）
        const messages = chat.messages.slice(-20)
        if (search) {
          write({ type: 'think', text: '正在联网搜索…' })
          try {
            const found = await this.api('/v1/tools/search', {
              method: 'POST',
              body: JSON.stringify({ query: text }),
              signal: controller.signal,
            })
            const results = (found?.results ?? []).slice(0, 5)
            if (results.length > 0) {
              const ctx = results
                .map((r, i) => `[${i + 1}] ${safeStr(r.title)}\n${safeStr(r.summary).slice(0, 500)}\n来源：${safeStr(r.url)}`)
                .join('\n\n')
              messages.push({
                role: 'system',
                content: '以下是实时联网搜索结果，请据此回答，并在引用处标注来源编号：\n\n' + ctx,
              })
              write({ type: 'think', text: '找到 ' + results.length + ' 条实时结果' })
            }
          } catch (error) {
            if (error.name === 'AbortError') throw error
            write({ type: 'think', text: '搜索失败，改用模型自身知识回答' })
          }
        }

        messages.push({ role: 'user', content: text })

        const payload = {
          model,
          messages,
          stream: true,
          stream_options: { include_usage: true },
        }
        if (thinking) {
          payload.thinking = { type: 'enabled' }
          payload.reasoning_effort = safeStr(body?.effort) || 'high'
        }

        const response = await fetch(API_BASE + '/chat/completions', {
          method: 'POST',
          headers: { ...this.headers(), accept: 'text/event-stream' },
          body: JSON.stringify(payload),
          signal: controller.signal,
        })
        if (!response.ok) {
          const detail = await response.text().catch(() => '')
          throw new Error('上游 HTTP ' + response.status + (detail === '' ? '' : '：' + detail.slice(0, 200)))
        }

        const reader = response.body.getReader()
        const decoder = new TextDecoder()
        let buffer = ''
        let answer = ''
        let reasoning = ''
        let done = false

        while (!done) {
          const { value, done: streamDone } = await reader.read()
          if (streamDone) break
          buffer += decoder.decode(value, { stream: true })
          const lines = buffer.split('\n')
          buffer = lines.pop() ?? ''
          for (const line of lines) {
            const trimmed = line.trim()
            if (trimmed === '' || trimmed.startsWith(':')) continue
            if (!trimmed.startsWith('data:')) continue
            const raw = trimmed.slice(5).trim()
            if (raw === '[DONE]') { done = true; break }
            let event
            try { event = JSON.parse(raw) } catch { continue }
            const delta = event?.choices?.[0]?.delta
            if (delta === undefined) continue
            // 思考链单独发，手表可选择显示
            if (typeof delta.reasoning_content === 'string' && delta.reasoning_content !== '') {
              reasoning += delta.reasoning_content
              write({ type: 'think', text: delta.reasoning_content })
            }
            if (typeof delta.content === 'string' && delta.content !== '') {
              answer += delta.content
              write({ type: 'delta', text: delta.content })
            }
          }
        }

        // 落盘会话（官方 API 无状态，历史必须自己存）
        chat.messages.push({ role: 'user', content: text })
        chat.messages.push({ role: 'assistant', content: answer })
        if (chat.title === '') chat.title = text.slice(0, 30)
        this.save()

        write({ type: 'done' })
      } catch (error) {
        if (error.name === 'AbortError') write({ type: 'done' })
        else write({ type: 'error', message: String(error?.message ?? error) })
      } finally {
        clearInterval(beat)
        this.streams.delete(chatId)
        if (!res.writableEnded) res.end()
      }
      return
    }

    json(res, 404, { ok: false, error: '未知 DeepSeek 接口' })
  }
}