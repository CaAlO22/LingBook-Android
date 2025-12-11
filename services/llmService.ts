import { AISettings, Fragment } from '../types';

export const LLMService = {
  extractResponsesText(d: any): string | null {
    if (!d) return null;
    if (typeof d.delta === 'string') return d.delta; // stream delta
    if (typeof d.output_text === 'string') return d.output_text;
    if (Array.isArray(d.content) && typeof d.content[0]?.text === 'string') return d.content[0].text;
    if (d.response?.output_text && typeof d.response.output_text === 'string') return d.response.output_text;
    if (typeof d.text === 'string') return d.text;
    if (Array.isArray(d.output)) {
      for (const item of d.output) {
        if (item?.type === 'message') {
          if (Array.isArray(item.content)) {
            for (const c of item.content) {
              if (c?.type === 'output_text' && typeof c.text === 'string') return c.text;
              if (typeof c?.text === 'string') return c.text;
              if (typeof c?.content === 'string') return c.content;
            }
          }
          if (typeof item.text === 'string') return item.text;
          if (typeof item.output_text === 'string') return item.output_text;
          if (typeof item.delta === 'string') return item.delta;
        }
      }
      for (const item of d.output) {
        if (item?.type === 'reasoning') {
          if (typeof item.delta === 'string') return item.delta;
          if (typeof item.thinking === 'string') return item.thinking;
          if (item?.thinking && typeof item.thinking.delta === 'string') return item.thinking.delta;
          if (Array.isArray(item.thinking?.tokens)) {
            const t = item.thinking.tokens.map((x: any) => (typeof x?.text === 'string' ? x.text : '')).join('');
            if (t) return t;
          }
          const sum = item.summary;
          if (Array.isArray(sum)) {
            for (const s of sum) {
              if (typeof s?.text === 'string') return s.text;
            }
          }
        }
      }
    }
    // shallow scan for any 'delta' string
    for (const k of ['delta', 'output_text_delta', 'text_delta']) {
      if (typeof (d as any)[k] === 'string') return String((d as any)[k]);
    }
    return null;
  },
  resolveEndpoint(baseUrl?: string): string {
    const url = (baseUrl || 'https://api.openai.com/v1').replace(/\/$/, '');
    if (/\/responses(\/)?$/i.test(url)) return url;
    if (/\/chat\/completions(\/)?$/i.test(url)) return url;
    if (/\/v\d+(\/)?$/i.test(url)) return `${url}/chat/completions`;
    return `${url}/chat/completions`;
  },
  // 规则：不要在任何工作提示弹窗中屏蔽“思考/推理/分析”等内容；保持完整展示链路。
  // 说明：此前曾在 sanitizeOutput 中移除 <thinking>/<analysis> 等块以及以“思考/分析/推理/理由/思维链”开头的段落，现已取消。
  //      保留去重与基本提取逻辑，但不再主动删除思考内容。
  sanitizeOutput(text: string): string {
    if (!text) return "";
    try {
      const obj = JSON.parse(text);
      const keys = [
        "final_answer",
        "final",
        "answer",
        "output",
        "output_text",
        "response",
        "content",
        "text"
      ];
      for (const k of keys) {
        if (obj && typeof obj === "object" && k in obj && typeof (obj as any)[k] === "string") {
          return String((obj as any)[k]).trim();
        }
      }
    } catch {}
    const capture = [
      /<final_answer>[\s\S]*?<\/final_answer>/i,
      /<final>[\s\S]*?<\/final>/i,
      /<answer>[\s\S]*?<\/answer>/i,
      /<output>[\s\S]*?<\/output>/i
    ];
    for (const re of capture) {
      const m = text.match(re);
      if (m) {
        return m[0].replace(/<\/?[^>]+>/g, "").trim();
      }
    }
    const prefer = [
      /(?:最终答案|答案)[:：]\s*([\s\S]*)/i,
      /Final\s*Answer[:：]?\s*([\s\S]*)/i,
      /Answer[:：]?\s*([\s\S]*)/i,
      /Output[:：]?\s*([\s\S]*)/i
    ];
    for (const re of prefer) {
      const m = text.match(re);
      if (m && m[1]) return m[1].trim();
    }
    // 不移除思考/推理内容；仅进行基本的修剪与去重
    let cleaned = String(text).trim();

    // Deduplicate: remove exact consecutive duplication of the whole note
    const headerMatch = cleaned.match(/^#\s+.+$/m);
    if (headerMatch) {
      const h = headerMatch[0];
      const firstIdx = cleaned.indexOf(h);
      const secondIdx = cleaned.indexOf(h, firstIdx + h.length);
      if (secondIdx > firstIdx) {
        const firstPart = cleaned.slice(firstIdx, secondIdx).trim();
        const secondPart = cleaned.slice(secondIdx).trim();
        if (firstPart && firstPart === secondPart) return firstPart;
      }
    }
    // Fallback: if entire string is doubled exactly
    const s = cleaned;
    if (s.length % 2 === 0) {
      const half = s.slice(0, s.length / 2).trim();
      const other = s.slice(s.length / 2).trim();
      if (half && half === other) return half;
    }
    return cleaned;
  },
  async callOpenAI(prompt: string, settings: AISettings, systemPrompt?: string): Promise<string> {
    if (!settings.apiKey) throw new Error("API Key is required for OpenAI provider");
    const endpoint = this.resolveEndpoint(settings.baseUrl);
    const isResponses = /\/responses(\/)?$/i.test(endpoint);
    
    const messages = [
      { role: "system", content: systemPrompt || "你是一个有用的助手。" },
      { role: "user", content: prompt }
    ];

    const response = await fetch(endpoint, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${settings.apiKey}`
      },
      body: JSON.stringify(
        isResponses
          ? {
              model: settings.modelName || 'gpt-4o',
              input: systemPrompt
                ? `System: ${systemPrompt}\n\nUser: ${prompt}`
                : prompt,
              // 规则：要求模型提供思考过程；若模型支持 responses reasoning，将返回 reasoning 流
              reasoning: { effort: 'medium' }
            }
          : {
              model: settings.modelName || 'gpt-4o',
              messages: messages,
              temperature: 0.7,
            }
      )
    });

    if (!response.ok) {
      let msg = "OpenAI API request failed";
      try {
        const error = await response.json();
        msg = error.error?.message || error.message || msg;
      } catch {
        msg = await response.text();
      }
      throw new Error(msg);
    }

    const data = await response.json();
    const raw = isResponses
      ? (this.extractResponsesText(data) ?? JSON.stringify(data))
      : (data.choices[0]?.message?.content || "");
    return this.sanitizeOutput(raw);
  },

  async generate(prompt: string, settings: AISettings, systemPrompt?: string): Promise<string> {
    return this.callOpenAI(prompt, settings, systemPrompt);
  },

  async callOpenAIStream(
    prompt: string,
    settings: AISettings,
    systemPrompt: string | undefined,
    onToken: (t: string) => void
  ): Promise<string> {
    if (!settings.apiKey) throw new Error('API Key is required for OpenAI provider');
    const endpoint = this.resolveEndpoint(settings.baseUrl);
    const isResponses = /\/responses(\/)?$/i.test(endpoint);

    const messages = [
      { role: 'system', content: systemPrompt || '你是一个有用的助手。' },
      { role: 'user', content: prompt }
    ];

    const body = isResponses
      ? {
          model: settings.modelName || 'gpt-4o',
          input: systemPrompt ? `System: ${systemPrompt}\n\nUser: ${prompt}` : prompt,
          stream: true,
          // 规则：要求模型提供思考过程；若模型支持 responses reasoning，将返回 reasoning 流
          reasoning: { effort: 'medium' }
        }
      : {
          model: settings.modelName || 'gpt-4o',
          messages,
          temperature: 0.7,
          stream: true
        };

    const resp = await fetch(endpoint, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${settings.apiKey}`
      },
      body: JSON.stringify(body)
    });

    if (!resp.ok) {
      let msg = 'OpenAI API request failed';
      try {
        const error = await resp.json();
        msg = error.error?.message || error.message || msg;
      } catch {
        msg = await resp.text();
      }
      throw new Error(msg);
    }

    const reader = resp.body!.getReader();
    const decoder = new TextDecoder();
    let acc = '';
    let buf = '';
    // 规则：工作提示弹窗必须完整显示模型的“reasoning/thinking/analysis”内容，严禁过滤或隐藏。
    // 实现：在流式解析中，当 type===reasoning 或存在 thinking/summary/tokens 字段时，直接将其加入 displayToken。
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const parts = buf.split(/\n/);
      buf = parts.pop() || '';
      for (const ln of parts) {
        const m = ln.match(/^data:\s*(.*)$/);
        if (!m) continue;
        const payload = m[1];
        if (payload === '[DONE]') continue;
        try {
          const obj = JSON.parse(payload);
          let displayToken = '';
          let finalToken = '';
          if (isResponses) {
            const type = String(obj?.type || '');
            let t = '';
            // 通用字符串通道
            if (typeof obj?.delta === 'string') t = String(obj.delta);
            else if (typeof obj?.text === 'string') t = String(obj.text);
            else if (typeof obj?.output_text === 'string') t = String(obj.output_text);

            if (/reasoning/i.test(type)) {
              // reasoning 流事件可能以多种结构出现，尽可能收集
              if (t) {
                displayToken = t;
              } else {
                const d = obj?.delta;
                if (d && typeof d === 'object') {
                  if (typeof d?.thinking === 'string') displayToken = String(d.thinking);
                  else if (typeof d?.summary === 'string') displayToken = String(d.summary);
                }
                const thinking = obj?.thinking;
                if (thinking) {
                  if (typeof thinking?.delta === 'string') displayToken += String(thinking.delta);
                  else if (Array.isArray(thinking?.tokens)) {
                    displayToken += thinking.tokens.map((x: any) => (typeof x?.text === 'string' ? x.text : '')).join('');
                  }
                }
              }
            } else if (/output_text/i.test(type) || /message/i.test(type)) {
              displayToken = t;
              finalToken = t;
            } else if (Array.isArray(obj.output)) {
              if (Array.isArray(obj.output)) {
                for (const item of obj.output) {
                  let t = '';
                  if (item?.type === 'message') {
                    if (Array.isArray(item.content)) {
                      for (const c of item.content) {
                        if (typeof c?.text === 'string') t += c.text;
                      }
                    }
                    if (typeof item.text === 'string') t += item.text;
                    if (typeof item.output_text === 'string') t += item.output_text;
                    if (typeof item.delta === 'string') t += item.delta;
                    finalToken += t;
                    displayToken += t;
                  } else if (item?.type === 'reasoning') {
                    if (typeof item.delta === 'string') displayToken += item.delta;
                    if (typeof item.thinking === 'string') displayToken += item.thinking;
                    if (item?.thinking && typeof item.thinking.delta === 'string') displayToken += item.thinking.delta;
                    if (Array.isArray(item.thinking?.tokens)) {
                      displayToken += item.thinking.tokens.map((x: any) => (typeof x?.text === 'string' ? x.text : '')).join('');
                    }
                    if (Array.isArray(item.summary)) {
                      displayToken += item.summary.map((s: any) => (typeof s?.text === 'string' ? s.text : '')).join('');
                    }
                  } else {
                    const any = this.extractResponsesText(item) || '';
                    displayToken += any;
                  }
                }
              }
            } else {
              const t = this.extractResponsesText(obj) || '';
              displayToken = t;
              if (typeof obj.type === 'string' && /output_text/i.test(obj.type)) {
                finalToken = t;
              } else if (obj.response?.output_text) {
                finalToken = String(obj.response.output_text);
              }
            }
          } else {
            const t = String(obj.choices?.[0]?.delta?.content || '');
            displayToken = t;
            finalToken = t;
          }
          if (displayToken) onToken(displayToken);
          if (finalToken) acc += finalToken;
        } catch {}
      }
    }
    return this.sanitizeOutput(acc || '');
  },

  async testConnection(settings: AISettings): Promise<{ ok: boolean; message: string }> {
    try {
      const output = await this.generate('PING', settings, '只回复OK');
      const ok = /\bok\b/i.test(output || '');
      return { ok, message: ok ? '连接正常' : `返回异常: ${output}` };
    } catch (e: any) {
      return { ok: false, message: e?.message || String(e) };
    }
  },

  async mergeFragment(currentNote: string, newFragments: Fragment[], settings: AISettings, instruction?: string): Promise<string> {
    const systemPrompt = "你是一个知识聚合专家。你的任务是将一系列新的信息片段无缝地整合到现有的结构化笔记（Markdown格式）中。保持结构、清晰度和语气。如果新的片段重复了现有信息，则进行合并或丢弃。如果是新的信息，请找到最佳插入位置或创建新部分。不要添加对话式填充,只能输出更新后的完整Markdown笔记。你的输出内容也不要包含你的“注：。。。”之类的说明。";
    const newFragmentsContent = newFragments.map(f => f.content).join('\n\n---\n\n'); // 拼接所有新片段
    const userPref = instruction ? `\n\n用户整理偏好:\n${instruction}\n` : '';
    const prompt = `现有笔记:\n${currentNote}\n\n新的片段（多条）:\n${newFragmentsContent}${userPref}\n输出更新后的完整Markdown笔记（仅限笔记内容）：`;
    return this.generate(prompt, settings, systemPrompt);
  },

  async streamMergeFragment(
    currentNote: string,
    newFragments: Fragment[],
    settings: AISettings,
    onToken: (t: string) => void,
    instruction?: string
  ): Promise<string> {
    const systemPrompt = "你是一个知识聚合专家。你的任务是将一系列新的信息片段无缝地整合到现有的结构化笔记（Markdown格式）中。保持结构、清晰度和语气。如果新的片段重复了现有信息，则进行合并或丢弃。如果是新的信息，请找到最佳插入位置或创建新部分。不要添加对话式填充，只输出更新后的完整Markdown笔记。你的输出内容也不要包含你的“（注：。。。”之类的说明。";
    const newFragmentsContent = newFragments.map(f => f.content).join('\n\n---\n\n');
    const userPref = instruction ? `\n\n用户整理偏好:\n${instruction}\n` : '';
    const prompt = `现有笔记:\n${currentNote}\n\n新的片段（多条）:\n${newFragmentsContent}${userPref}\n输出更新后的完整Markdown笔记（仅限笔记内容）：`;
    return this.callOpenAIStream(prompt, settings, systemPrompt, onToken);
  },

  async refineNote(fragments: Fragment[], currentNote: string, settings: AISettings, instruction?: string): Promise<string> {
    const systemPrompt = "你是一个专业的知识架构师。你的任务是基于用户收集的所有原始碎片信息，重新构建一份逻辑严密、结构清晰的完整笔记。";
    
    // 拼接所有碎片内容
    const allFragmentsContent = fragments.map((f, index) => `碎片 ${index + 1} (${new Date(f.timestamp).toLocaleDateString()}): ${f.content}`).join('\n---\n');
    
    const pref = instruction ? `\n6. 用户整理偏好：${instruction}\n` : '';
    const prompt = `以下是该主题下收集的【全部原始碎片流】：\n\n${allFragmentsContent}\n\n----------------\n\n 【任务要求】：\n1. 请基于“全部原始碎片流”重新整理这份笔记。\n2. 你可以完全打散旧的结构，根据碎片之间的逻辑关系重新组织大纲。\n3. 合并重复的观点，将零散的信息点串联成通顺的段落。\n4. 使用 Markdown 格式输出（包含一级标题、二级标题、列表等）。\n5. 确保没有遗漏重要的碎片信息。${pref}\n请直接输出重构后的 Markdown 内容：`;
    
    return this.generate(prompt, settings, systemPrompt);
  },

  async streamRefineNote(
    fragments: Fragment[],
    currentNote: string,
    settings: AISettings,
    onToken: (t: string) => void,
    instruction?: string
  ): Promise<string> {
    const systemPrompt = '你是一个专业的知识架构师。你的任务是基于用户收集的所有原始碎片信息，重新构建一份逻辑严密、结构清晰的完整笔记。';
    const allFragmentsContent = fragments.map((f, index) => `碎片 ${index + 1} (${new Date(f.timestamp).toLocaleDateString()}): ${f.content}`).join('\n---\n');
    const pref = instruction ? `\n6. 用户整理偏好：${instruction}\n` : '';
    const prompt = `以下是该主题下收集的【全部原始碎片流】：\n\n${allFragmentsContent}\n\n----------------\n\n【任务要求】：\n1. 请基于“全部原始碎片流”重新整理这份笔记。\n2. 你可以完全打散旧的结构，根据碎片之间的逻辑关系重新组织大纲。\n3. 合并重复的观点，将零散的信息点串联成通顺的段落。\n4. 使用 Markdown 格式输出（包含一级标题、二级标题、列表等）。\n5. 确保没有遗漏重要的碎片信息。${pref}\n请直接输出重构后的 Markdown 内容：`;
    return this.callOpenAIStream(prompt, settings, systemPrompt, onToken);
  },

  async chatWithNote(noteContent: string, question: string, settings: AISettings): Promise<string> {
    const systemPrompt = "你是一个有用的AI导师。请严格根据提供的上下文回答用户的问题。回答要简洁明了。";
    const prompt = `上下文:\n${noteContent}\n\n问题:\n${question}\n\n回答:`;
    return this.generate(prompt, settings, systemPrompt);
  },

  async generateStudyPlan(noteContent: string, settings: AISettings): Promise<string> {
    const systemPrompt = "你是一个教育规划者。请根据提供的笔记创建一个学习计划。";
    const prompt = `笔记:\n${noteContent}\n\n请根据这些笔记创建一个包含学习目标和复习问题的结构化学习计划。`;
    return this.generate(prompt, settings, systemPrompt);
  },

  async streamGenerateStudyPlan(
    noteContent: string,
    settings: AISettings,
    onToken: (t: string) => void
  ): Promise<string> {
    const systemPrompt = '你是一个教育规划者。请根据提供的笔记创建一个学习计划。';
    const prompt = `笔记:\n${noteContent}\n\n请根据这些笔记创建一个包含学习目标和复习问题的结构化学习计划。`;
    return this.callOpenAIStream(prompt, settings, systemPrompt, onToken);
  }
};
