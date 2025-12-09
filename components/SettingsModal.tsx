import React, { useState, useEffect } from 'react';
import { X, Settings as SettingsIcon, CheckCircle2 } from 'lucide-react';
import { useStore } from '../store/useStore';
import { APIProvider } from '../types';

interface Props {
  isOpen: boolean;
  onClose: () => void;
}

const SettingsModal: React.FC<Props> = ({ isOpen, onClose }) => {
  const { settings, setSettings } = useStore();
  const [formData, setFormData] = useState(settings);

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
            <label className="block text-sm font-medium text-gray-700 mb-1">提供商</label>
            <div className="relative">
              <select
                value={formData.provider}
                onChange={(e) => setFormData({ ...formData, provider: e.target.value as APIProvider })}
                className="w-full p-2 border border-gray-300 rounded-lg appearance-none bg-white focus:ring-2 focus:ring-stone-400 focus:outline-none"
              >
                <option value="gemini">Google Gemini</option>
                <option value="openai">OpenAI 兼容</option>
              </select>
            </div>
          </div>

          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">模型名称</label>
            <input
              type="text"
              value={formData.modelName}
              onChange={(e) => setFormData({ ...formData, modelName: e.target.value })}
              placeholder={formData.provider === 'gemini' ? "gemini-2.5-flash" : "gpt-4o"}
              className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
            />
          </div>

          {formData.provider === 'gemini' ? (
             <div className="p-3 bg-green-50 border border-green-200 rounded-lg flex items-start gap-3">
                <CheckCircle2 className="text-green-600 mt-0.5" size={18} />
                <div>
                  <p className="text-sm font-medium text-green-800">内置 Gemini 支持</p>
                  <p className="text-xs text-green-600 mt-1">
                    无需 API 密钥。灵记正在安全地使用集成的 Google Gemini API 密钥。
                  </p>
                </div>
             </div>
          ) : (
            <>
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
            </>
          )}
        </div>

        <div className="mt-8 flex justify-end">
          <button
            onClick={handleSave}
            className="px-4 py-2 bg-stone-800 text-white rounded-lg hover:bg-stone-700 transition-colors font-medium"
          >
            保存配置
          </button>
        </div>
      </div>
    </div>
  );
};

export default SettingsModal;