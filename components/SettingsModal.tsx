import React, { useState, useEffect } from 'react';
import { X, Settings as SettingsIcon } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';

interface Props {
  isOpen: boolean;
  onClose: () => void;
}

const SettingsModal: React.FC<Props> = ({ isOpen, onClose }) => {
  const { settings, setSettings } = useStore();
  const [formData, setFormData] = useState(settings);
  const [testing, setTesting] = useState(false);
  const [testMsg, setTestMsg] = useState<string | null>(null);

  // Sync state when opening
  useEffect(() => {
    if (isOpen) {
      setFormData(settings);
    }
  }, [isOpen, settings]);

  if (!isOpen) return null;

  const handleSave = () => {
    const dataToSave = {
      ...formData,
      provider: formData.provider || 'openai'
    };
    setSettings(dataToSave);
    onClose();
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

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30 backdrop-blur-sm p-4">
      <div className="bg-white rounded-2xl shadow-xl w-full max-w-[96vw] sm:max-w-2xl md:max-w-3xl lg:max-w-4xl xl:max-w-5xl 2xl:max-w-6xl p-6 animate-in fade-in zoom-in duration-200">
        <div className="flex justify-between items-center mb-6">
          <h2 className="text-xl font-bold text-gray-800 flex items-center gap-2">
            <SettingsIcon size={20} /> 设置
          </h2>
          <button onClick={onClose} className="p-1 hover:bg-gray-100 rounded-full">
            <X size={20} className="text-gray-500" />
          </button>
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

        <div className="mt-8 flex justify-between items-center gap-4">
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
      </div>
    </div>
  );
};

export default SettingsModal;
