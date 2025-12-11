import React from 'react';
import { Loader2 } from 'lucide-react';
import { useStore } from '../store/useStore';

// 规则：AI 的工作提示弹窗必须完整展示模型的思考/推理内容，禁止屏蔽或裁剪。
// 实现：processingStreamLine 直接显示流式 reasoning/thinking/analysis 文本，不做过滤。
const ProcessingDialog: React.FC = () => {
  const { isProcessing, processingMessage, processingStreamLine } = useStore();
  if (!isProcessing) return null;
  return (
    <div className="fixed inset-0 z-[70] flex items-end justify-center bg-white/85 backdrop-blur-sm p-3">
      <div className="bg-white rounded-xl shadow-xl w-full max-w-md">
        <div className="flex items-center gap-2 px-4 py-3 border-b border-stone-200">
          <Loader2 size={18} className="text-purple-600 animate-spin" />
          <div className="flex-1">
            <p className="text-xs font-medium text-stone-800">{processingMessage || 'AI 正在工作中...'}</p>
          </div>
        </div>
        <div className="px-4 py-3">
          <div className="border border-stone-200 rounded-lg bg-stone-50">
            <div className="p-2 font-mono text-[12px] leading-relaxed text-stone-700 whitespace-pre-wrap break-words max-h-64 overflow-y-auto no-scrollbar">
              {processingStreamLine || ''}
            </div>
          </div>
        </div>
      </div>
    </div>
  );
};

export default ProcessingDialog;
