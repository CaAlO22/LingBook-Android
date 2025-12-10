import { AISettings, Fragment } from '../types';

export const LLMService = {
  extractResponsesText(d: any): string | null {
    if (!d) return null;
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
        }
      }
      for (const item of d.output) {
        if (item?.type === 'reasoning') {
          const sum = item.summary;
          if (Array.isArray(sum)) {
            for (const s of sum) {
              if (typeof s?.text === 'string') return s.text;
            }
          }
        }
      }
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
    const removeBlocks = [
      /<thinking>[\s\S]*?<\/thinking>/gi,
      /<thought>[\s\S]*?<\/thought>/gi,
      /<analysis>[\s\S]*?<\/analysis>/gi,
      /<reasoning>[\s\S]*?<\/reasoning>/gi,
      /<scratchpad>[\s\S]*?<\/scratchpad>/gi
    ];
    let cleaned = text;
    for (const re of removeBlocks) cleaned = cleaned.replace(re, "");
    cleaned = cleaned.replace(/^(?:\s*(?:思考|分析|推理|理由|思维链)[:：][\s\S]*?)(?:\n{2,}|$)/mi, "");
    return cleaned.trim();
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

  async mergeFragment(currentNote: string, newFragments: Fragment[], settings: AISettings): Promise<string> {
    const systemPrompt = "你是一个知识聚合专家。你的任务是将一系列新的信息片段无缝地整合到现有的结构化笔记（Markdown格式）中。保持结构、清晰度和语气。如果新的片段重复了现有信息，则进行合并或丢弃。如果是新的信息，请找到最佳插入位置或创建新部分。不要添加对话式填充，只输出更新后的完整Markdown笔记。";
    const newFragmentsContent = newFragments.map(f => f.content).join('\n\n---\n\n'); // 拼接所有新片段
    const prompt = `现有笔记:\n${currentNote}\n\n新的片段（多条）:\n${newFragmentsContent}\n\n输出更新后的完整Markdown笔记（仅限笔记内容）：`;
    return this.generate(prompt, settings, systemPrompt);
  },

  async refineNote(fragments: Fragment[], currentNote: string, settings: AISettings): Promise<string> {
    const systemPrompt = "你是一个专业的知识架构师。你的任务是基于用户收集的所有原始碎片信息，重新构建一份逻辑严密、结构清晰的完整笔记。";
    
    // 拼接所有碎片内容
    const allFragmentsContent = fragments.map((f, index) => `碎片 ${index + 1} (${new Date(f.timestamp).toLocaleDateString()}): ${f.content}`).join('\n---\n');
    
    const prompt = `以下是该主题下收集的【全部原始碎片流】：\n\n${allFragmentsContent}\n\n----------------\n\n以下是【当前笔记版本】（仅供参考结构，以碎片内容为准）：\n${currentNote}\n\n----------------\n\n【任务要求】：\n1. 请基于“全部原始碎片流”重新整理这份笔记。\n2. 你可以完全打散旧的结构，根据碎片之间的逻辑关系重新组织大纲。\n3. 合并重复的观点，将零散的信息点串联成通顺的段落。\n4. 使用 Markdown 格式输出（包含一级标题、二级标题、列表等）。\n5. 确保没有遗漏重要的碎片信息。\n\n请直接输出重构后的 Markdown 内容：`;
    
    return this.generate(prompt, settings, systemPrompt);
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
  }
};
