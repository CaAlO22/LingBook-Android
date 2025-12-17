import React, { useState, useEffect } from 'react';
import { ChevronLeft, Settings as SettingsIcon, Trash2, Cpu } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';
import ConfirmDialog from './ConfirmDialog';

interface Props {
  onBack: () => void;
}

const SettingsPage: React.FC<Props> = ({ onBack }) => {
  const { settings, setSettings, clearCache } = useStore();
  const [formData, setFormData] = useState(settings);
  const [testing, setTesting] = useState(false);
  const [testMsg, setTestMsg] = useState<string | null>(null);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [section, setSection] = useState<'home' | 'ai' | 'cache'>('home');

  useEffect(() => {
    setFormData(settings);
  }, [settings]);

  const handleSave = () => {
    const dataToSave = {
      ...formData,
      provider: formData.provider || 'openai'
    };
    setSettings(dataToSave);
    alert('配置已保存');
  };

  const handleTest = async () => {
    setTesting(true);
    setTestMsg(null);
    try {
      const res = await LLMService.testConnection(formData);
      setTestMsg(res.message);
    } finally {
      setTesting(false);
    }
  };

  const handleClear = () => {
    clearCache();
    setConfirmOpen(false);
  };

  return (
    <div className="flex-1 flex flex-col h-full">
      <header className="h-14 flex items-center justify-between px-4 border-b border-stone-100 bg-paper/50 backdrop-blur z-20">
        <div className="flex items-center gap-3 min-w-0">
          <button 
            onClick={() => { section === 'home' ? onBack() : setSection('home'); }} 
            className="flex items-center gap-1 pr-3 pl-1 py-1.5 hover:bg-stone-100 rounded-lg text-stone-600 transition-colors flex-shrink-0"
            title="返回"
          >
            <ChevronLeft size={22} />
            <span className="text-sm font-medium">返回</span>
          </button>
          <h2 className="font-serif font-bold text-lg text-stone-800 truncate">
            {section === 'home' ? '设置' : section === 'ai' ? 'AI 配置' : '缓存清理'}
          </h2>
        </div>
      </header>

      {section === 'home' && (
        <div className="flex-1 overflow-y-auto no-scrollbar px-6 py-6 mx-auto w-[80vw]">
          <div className="grid grid-cols-1 gap-4">
            <button
              onClick={() => setSection('ai')}
              className="flex items-center justify-between p-4 bg白色 border border-stone-200 rounded-xl hover:bg-stone-50 transition-colors"
            >
              <div className="flex items-center gap-3">
                <Cpu size={18} className="text-stone-700" />
                <div>
                  <div className="text-sm font-bold text-stone-800">AI 配置</div>
                  <div className="text-xs text-stone-500">模型、基础 URL、API Key</div>
                </div>
              </div>
              <span className="text-stone-400">›</span>
            </button>
            <button
              onClick={() => setSection('cache')}
              className="flex items-center justify-between p-4 bg-white border border-stone-200 rounded-xl hover:bg-stone-50 transition-colors"
            >
              <div className="flex items-center gap-3">
                <Trash2 size={18} className="text-red-600" />
                <div>
                  <div className="text-sm font-bold text-stone-800">缓存清理</div>
                  <div className="text-xs text-stone-500">清除非用户数据以修复异常</div>
                </div>
              </div>
              <span className="text-stone-400">›</span>
            </button>
          </div>
        </div>
      )}

      {section === 'ai' && (
        <div className="flex-1 overflow-y-auto no-scrollbar px-6 py-6 max-w-none">
          <section className="bg-white rounded-xl shadow-sm border border-stone-200 p-6 w-full">
            <div className="flex items-center gap-2 mb-4">
              <SettingsIcon size={18} className="text-stone-700" />
              <h3 className="text-base font-bold text-stone-800">AI 配置</h3>
            </div>
            <div className="space-y-4">
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">模型来源</label>
                <select
                  value={formData.provider || 'openai'}
                  onChange={(e) => {
                    const p = e.target.value as any;
                    let newData = { ...formData, provider: p };
                    if (p === 'doubao') {
                       newData.baseUrl = 'https://ark.cn-beijing.volces.com/api/v3/chat/completions';
                       newData.modelName = ''; 
                     } else if (p === 'xiaomi') {
                        // Use local proxy to avoid CORS
                        newData.baseUrl = '/api/xiaomi/chat/completions';
                        newData.modelName = 'mimo-v2-flash';
                        newData.enableThinking = false;
                     } else if (p === 'openai' && (formData.provider === 'doubao' || formData.provider === 'xiaomi')) {
                       // switch back to custom/openai, maybe clear or keep
                       newData.baseUrl = '';
                    }
                    setFormData(newData);
                  }}
                  className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none bg-white"
                >
                  <option value="openai">OpenAI (自定义)</option>
                  <option value="doubao">火山引擎</option>
                  <option value="xiaomi">小米开放平台</option>
                </select>
              </div>

              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">模型名称</label>
                <input
                  type="text"
                  value={formData.modelName}
                  onChange={(e) => setFormData({ ...formData, modelName: e.target.value })}
                  placeholder={formData.provider === 'doubao' ? "ep-202... (Endpoint ID)" : formData.provider === 'xiaomi' ? "mimo-v2-flash" : "gpt-4o"}
                  className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
                />
                {formData.provider === 'doubao' && (
                  <p className="text-xs text-stone-500 mt-1">请填写火山引擎方舟平台的接入点 ID (Endpoint ID)。</p>
                )}
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">基础 URL</label>
                <input
                  type="text"
                  value={formData.baseUrl}
                  onChange={(e) => setFormData({ ...formData, baseUrl: e.target.value })}
                  placeholder="例如：https://api.openai.com/v1"
                  className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
                />
                <p className="text-xs text-gray-500 mt-1">
                  {formData.provider === 'doubao' || formData.provider === 'xiaomi' ? '默认为官方/平台接口地址。' : '官方接口请留空。'}
                </p>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">API 密钥</label>
                <input
                  type="password"
                  value={formData.apiKey}
                  onChange={(e) => setFormData({ ...formData, apiKey: e.target.value })}
                  placeholder="sk-..."
                  className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
                />
                <p className="text-xs text-orange-500 mt-1">本地存储在您的浏览器中。</p>
              </div>

              {formData.provider === 'xiaomi' && (
                <div className="flex items-center gap-2 pt-2">
                  <input
                    type="checkbox"
                    id="enableThinking"
                    checked={formData.enableThinking || false}
                    onChange={(e) => setFormData({ ...formData, enableThinking: e.target.checked })}
                    className="w-4 h-4 text-stone-600 rounded focus:ring-stone-500"
                  />
                  <label htmlFor="enableThinking" className="text-sm font-medium text-gray-700 select-none cursor-pointer">
                    启用思考 (Thinking)
                  </label>
                </div>
              )}
            </div>
            <div className="mt-6 flex justify-between items-center gap-4">
              <div className="text-sm text-stone-500 min-h-[1.5rem] flex-1 break-all">{testMsg}</div>
              <div className="flex gap-2 flex-shrink-0">
                <button
                  onClick={handleTest}
                  disabled={testing}
                  className={`px-3 py-2 rounded-lg border ${testing ? 'bg-stone-200 text-stone-500' : 'bg-white text-stone-700 hover:bg-stone-50 border-stone-200'}`}
                >
                  {testing ? '测试中...' : '测试连接'}
                </button>
                <button
                  onClick={handleSave}
                  className="px-4 py-2 bg-stone-800 text-white rounded-lg hover:bg-stone-700 transition-colors font-medium"
                >
                  保存配置
                </button>
              </div>
            </div>
          </section>
        </div>
      )}

      {section === 'cache' && (
        <div className="flex-1 overflow-y-auto no-scrollbar px-6 py-6 max-w-none">
          <section className="bg-white rounded-xl shadow-sm border border-stone-200 p-6 w-full">
            <div className="flex items-center gap-2 mb-4">
              <Trash2 size={18} className="text-red-600" />
              <h3 className="text-base font-bold text-stone-800">缓存清理</h3>
            </div>
            <p className="text-sm text-stone-600 mb-4">
              清除所有非用户数据（如处理状态、回档缓存等），用于尝试修复异常。
            </p>
            <button
              onClick={() => setConfirmOpen(true)}
              className="px-4 py-2 bg-red-600 text-white rounded-lg hover:bg-red-500 transition-colors font-medium"
            >
              清理缓存
            </button>
          </section>
        </div>
      )}

      <ConfirmDialog
        isOpen={confirmOpen}
        title="确认清理缓存"
        message="这将移除回档缓存与处理状态，不影响您的笔记与片段。是否继续？"
        danger
        confirmText="确认清理"
        cancelText="取消"
        onConfirm={handleClear}
        onCancel={() => setConfirmOpen(false)}
      />
    </div>
  );
}

export default SettingsPage;
