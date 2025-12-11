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
    setSettings(formData);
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
      <div className="bg-white rounded-2xl shadow-xl w-full max-w-md p-6 animate-in fade-in zoom-in duration-200">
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
            <label className="block text-sm font-medium text-gray-700 mb-1">模型名称</label>
            <input
              type="text"
              value={formData.modelName}
              onChange={(e) => setFormData({ ...formData, modelName: e.target.value })}
              placeholder="gpt-4o"
              className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
            />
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
            <p className="text-xs text-gray-500 mt-1">官方接口请留空。</p>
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
        </div>

        <div className="mt-8 flex justify-between items-center">
          <div className="text-sm text-stone-500 h-6">{testMsg}</div>
          <div className="flex gap-2">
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
