import { GoogleGenAI } from "@google/genai";
import { AISettings, Fragment } from '../types';

export const LLMService = {
  async callOpenAI(prompt: string, settings: AISettings, systemPrompt?: string): Promise<string> {
    if (!settings.apiKey) throw new Error("API Key is required for OpenAI provider");
    
    const messages = [
      { role: "system", content: systemPrompt || "你是一个有用的助手。" },
      { role: "user", content: prompt }
    ];

    const response = await fetch(`${settings.baseUrl}/chat/completions`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${settings.apiKey}`
      },
      body: JSON.stringify({
        model: settings.modelName || 'gpt-4o',
        messages: messages,
        temperature: 0.7
      })
    });

    if (!response.ok) {
      const error = await response.json();
      throw new Error(error.error?.message || "OpenAI API request failed");
    }

    const data = await response.json();
    return data.choices[0]?.message?.content || "";
  },

  async callGemini(prompt: string, settings: AISettings, systemPrompt?: string): Promise<string> {
    // Initialize Gemini with the environment variable API key exclusively.
    const ai = new GoogleGenAI({ apiKey: process.env.API_KEY });
    
    // Use the model name from settings or fallback to a default recommendation
    const modelId = settings.modelName || 'gemini-2.5-flash';
    
    try {
      const response = await ai.models.generateContent({
        model: modelId,
        contents: prompt,
        config: {
          systemInstruction: systemPrompt,
        }
      });
      return response.text || "";
    } catch (e: any) {
      throw new Error(`Gemini API Error: ${e.message}`);
    }
  },

  async generate(prompt: string, settings: AISettings, systemPrompt?: string): Promise<string> {
    if (settings.provider === 'gemini') {
      return this.callGemini(prompt, settings, systemPrompt);
    } else {
      return this.callOpenAI(prompt, settings, systemPrompt);
    }
  },

  async mergeFragment(currentNote: string, newFragments: Fragment[], settings: AISettings): Promise<string> {
    const systemPrompt = "你是一个知识聚合专家。你的任务是将一系列新的信息片段无缝地整合到现有的结构化笔记（Markdown格式）中。保持结构、清晰度和语气。如果新的片段重复了现有信息，则进行合并或丢弃。如果是新的信息，请找到最佳插入位置或创建新部分。不要添加对话式填充，只输出更新后的完整Markdown笔记。";
    const newFragmentsContent = newFragments.map(f => f.content).join('\n\n---\n\n'); // 拼接所有新片段
    const prompt = `现有笔记:\n${currentNote}\n\n新的片段（多条）:\n${newFragmentsContent}\n\n输出更新后的完整Markdown笔记（仅限笔记内容）：`;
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