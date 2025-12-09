import React, { useState, useEffect, useRef } from 'react';
import { Send, Sparkles, AlertCircle, Loader2, MessageSquare } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';
import { Subject } from '../types';

interface Props {
  activeTab: 'stream' | 'note' | 'plan';
  currentSubject: Subject | null;
}

const InputCapsule: React.FC<Props> = ({ activeTab, currentSubject }) => {
  const [input, setInput] = useState('');
  const [similarityWarning, setSimilarityWarning] = useState<string | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const { 
    addFragment, 
    settings, 
    setIsProcessing, 
    updateAggregatedNote, 
    isProcessing,
    processingMessage,
    completeBatchMerge
  } = useStore();

  // Auto-focus when switching to stream tab
  useEffect(() => {
    if (activeTab === 'stream') {
      inputRef.current?.focus();
    }
  }, [activeTab]);

  // Similarity Check
  useEffect(() => {
    if (activeTab === 'stream' && input.length > 5 && currentSubject) {
      const found = currentSubject.fragments.find((f: any) => 
        f.content.toLowerCase().includes(input.toLowerCase())
      );
      if (found) {
        setSimilarityWarning("存在相似片段！");
      } else {
        setSimilarityWarning(null);
      }
    } else {
      setSimilarityWarning(null);
    }
  }, [input, activeTab, currentSubject]);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!input.trim() || isProcessing || !currentSubject) return;

    const text = input.trim();
    setInput('');
    setSimilarityWarning(null);

    if (activeTab === 'stream') {
      const shouldPerformBatchMerge = addFragment(text);
      
      if (shouldPerformBatchMerge) {
        const freshSubjects = useStore.getState().subjects;
        const latestCurrentSubject = freshSubjects.find(s => s.id === currentSubject.id);
        
        if (!latestCurrentSubject) return;

        const fragmentsToMerge = latestCurrentSubject.unmergedFragments;

        setIsProcessing(true, "正在将新碎片织入笔记");
        try {
          const updatedNote = await LLMService.mergeFragment(
            latestCurrentSubject.aggregatedNote,
            fragmentsToMerge,
            settings
          );
          updateAggregatedNote(updatedNote);
          completeBatchMerge(currentSubject.id, fragmentsToMerge.map(f => f.id)); 
        } catch (error) {
          alert("AI 处理失败：" + (error instanceof Error ? error.message : "未知错误"));
        } finally {
          setIsProcessing(false);
        }
      }
    } else {
      setIsProcessing(true, "正在思考");
      try {
         const answer = await LLMService.chatWithNote(currentSubject.aggregatedNote, text, settings);
         const qaBlock = `\n\n---\n**问：** ${text}\n\n**答：** ${answer}\n---`;
         updateAggregatedNote(currentSubject.aggregatedNote + qaBlock);
         
      } catch (error) {
        alert("AI 助手失败：" + String(error));
      } finally {
        setIsProcessing(false);
      }
    }
  };

  const getPlaceholder = () => {
    if (activeTab === 'stream') return "输入知识碎片...";
    return "基于当前笔记提问...";
  };

  const getProcessingText = () => {
    if (processingMessage) return processingMessage;
    if (activeTab === 'stream') return '正在合并知识';
    return '正在思考';
  };

  return (
    <div className="fixed bottom-6 left-0 right-0 flex justify-center px-4 z-40">
      <div className="relative w-full max-w-2xl">
        {/* Similarity Warning - Glass Style */}
        {similarityWarning && !isProcessing && (
          <div className="absolute -top-14 left-0 right-0 flex justify-center pointer-events-none">
            <div className="backdrop-blur-md bg-orange-100/60 border border-orange-200/50 text-orange-900 text-xs px-4 py-2 rounded-2xl flex items-center shadow-lg animate-bounce">
              <AlertCircle size={14} className="mr-1.5" />
              {similarityWarning}
            </div>
          </div>
        )}

        {/* Processing Status - Liquid Glass Style */}
        {isProcessing && (
           <div className="absolute -top-16 left-0 right-0 flex justify-center pointer-events-none">
             <div className="bg-white/40 backdrop-blur-xl border border-white/40 px-5 py-2.5 rounded-2xl shadow-[0_8px_32px_0_rgba(31,38,135,0.1)] flex items-center gap-2.5 animate-in fade-in slide-in-from-bottom-2">
               <Loader2 size={18} className="text-purple-600 animate-spin" />
               <span className="text-sm font-medium text-stone-800">
                 灵记{getProcessingText()}...
               </span>
             </div>
           </div>
        )}
        <form 
          onSubmit={handleSubmit}
          className="relative transition-all duration-300 ease-out group"
          // 在原有基础上增强扭曲效果
        style={{
          borderRadius: '9999px', 
          backgroundColor: 'rgba(255, 255, 255, 0.25)', 
          backdropFilter: 'blur(15px) saturate(250%)',
          WebkitBackdropFilter: 'blur(2px) saturate(250%) brightness(1.1)',
          border: '1px solid rgba(255, 255, 255, 0.5)',
          boxShadow: `
            0 8px 24px -4px rgba(0, 0, 0, 0.15),
            inset 0 1px 2px 0 rgba(255, 255, 255, 0.95),
            inset 0 -1px 4px rgba(0, 0, 0, 0.08),
            inset 0 8px 16px rgba(255, 255, 255, 0.35),
            inset -2px 0 8px rgba(255, 255, 255, 0.2),
            inset 2px 0 8px rgba(255, 255, 255, 0.2)
          `,
          // 添加额外的滤镜效果
          filter: 'saturate(1.5)'
        }}
        >
          <div className="flex items-center p-2">
            <div className="pl-4 pr-3 text-stone-500/80 group-focus-within:text-stone-700 transition-colors">
              {activeTab === 'stream' ? <Sparkles size={20} /> : <MessageSquare size={20} className="text-purple-500/80" />}
            </div>
            
            <input
              ref={inputRef}
              type="text"
              value={input}
              onChange={(e) => setInput(e.target.value)}
              placeholder={getPlaceholder()}
              className="flex-1 bg-transparent border-none focus:outline-none text-stone-800 placeholder-stone-500/70 text-base font-medium h-10 px-1"
              style={{
                textShadow: '0 1px 1px rgba(255,255,255,0.5)' // Improves readability on transparent bg
              }}
            />
            
            <button 
              type="submit"
              disabled={isProcessing || !input.trim()}
              className={`p-2.5 rounded-full transition-all duration-300 transform active:scale-95 flex items-center justify-center backdrop-blur-sm ${
                input.trim() 
                  ? 'bg-stone-800/90 text-white shadow-lg translate-x-0 opacity-100 hover:bg-stone-900' 
                  : 'bg-stone-200/30 text-stone-400 translate-x-2 opacity-0 w-0 p-0 overflow-hidden'
              }`}
            >
              <Send size={18} />
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};

export default InputCapsule;