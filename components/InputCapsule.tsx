import React, { useState, useEffect, useRef } from 'react';
import { motion } from 'framer-motion';
import { Send, Sparkles, AlertCircle, Loader2, MessageSquare, X } from 'lucide-react';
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
  const streamBoxRef = useRef<HTMLDivElement>(null);
  const qaBoxRef = useRef<HTMLDivElement>(null);
  const { 
    addFragment, 
    settings, 
    setIsProcessing, 
    updateAggregatedNote, 
    isProcessing,
    processingMessage,
    processingStreamLine,
    completeBatchMerge
  } = useStore();

  // Auto-focus when switching to stream tab
  useEffect(() => {
    if (activeTab === 'stream' && !isProcessing) {
      inputRef.current?.focus();
    }
  }, [activeTab, isProcessing]);

  // Auto-scroll processing stream to bottom
  useEffect(() => {
    if (isProcessing && streamBoxRef.current) {
      streamBoxRef.current.scrollTo({ top: streamBoxRef.current.scrollHeight, behavior: 'smooth' });
    }
  }, [processingStreamLine, isProcessing]);

  const [qaResult, setQaResult] = useState<{ q: string; a: string } | null>(null);
  useEffect(() => {
    if (qaResult && qaBoxRef.current) {
      qaBoxRef.current.scrollTo({ top: qaBoxRef.current.scrollHeight, behavior: 'smooth' });
    }
  }, [qaResult]);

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
    if (!input.trim() || !currentSubject) return;

    const text = input.trim();
    setInput('');
    setSimilarityWarning(null);

    if (activeTab === 'stream') {
      const shouldPerformBatchMerge = addFragment(text);
      
      if (shouldPerformBatchMerge) {
        if (useStore.getState().isProcessing) {
          return;
        }
        const freshSubjects = useStore.getState().subjects;
        const latestCurrentSubject = freshSubjects.find(s => s.id === currentSubject.id);
        
        if (!latestCurrentSubject) return;

        const fragmentsToMerge = latestCurrentSubject.unmergedFragments;

        setIsProcessing(true, "正在将新碎片织入笔记");
        try {
          let acc = '';
          const updatedNote = await LLMService.streamMergeFragment(
            latestCurrentSubject.aggregatedNote,
            fragmentsToMerge,
            settings,
            (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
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
      if (isProcessing) return;
      setIsProcessing(true, "正在思考");
      try {
         let acc = '';
         const answer = await LLMService.callOpenAIStream(
           `上下文:\n${currentSubject.aggregatedNote}\n\n问题:\n${text}\n\n回答:`,
           settings,
           '你是一个有用的AI导师。请严格根据提供的上下文回答用户的问题。回答要简洁明了。',
           (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
         );
         setQaResult({ q: text, a: answer });
      } catch (error) {
        alert("AI 助手失败：" + String(error));
      } finally {
        setIsProcessing(false);
      }
    }
  };

  // Auto-trigger batch merge once processing finishes and threshold met
  useEffect(() => {
    if (!isProcessing && activeTab === 'stream' && currentSubject) {
      const freshSubjects = useStore.getState().subjects;
      const latestCurrentSubject = freshSubjects.find(s => s.id === currentSubject.id);
      if (!latestCurrentSubject) return;
      if (latestCurrentSubject.unmergedFragments.length >= latestCurrentSubject.nextMergeThreshold) {
        const fragmentsToMerge = latestCurrentSubject.unmergedFragments;
        setIsProcessing(true, "正在将新碎片织入笔记");
        (async () => {
          try {
            let acc = '';
            const updatedNote = await LLMService.streamMergeFragment(
              latestCurrentSubject.aggregatedNote,
              fragmentsToMerge,
              settings,
              (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
            );
            updateAggregatedNote(updatedNote);
            completeBatchMerge(latestCurrentSubject.id, fragmentsToMerge.map(f => f.id));
          } catch (error) {
            alert("AI 处理失败：" + (error instanceof Error ? error.message : "未知错误"));
          } finally {
            setIsProcessing(false);
          }
        })();
      }
    }
  }, [isProcessing, activeTab, currentSubject]);

  const getPlaceholder = () => {
    if (activeTab === 'stream') return "输入知识碎片...";
    return "基于当前笔记提问...";
  };

  const getProcessingText = () => {
    if (processingMessage) return processingMessage;
    if (activeTab === 'stream') return '正在编织知识';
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

        {/* 规则：AI 的工作提示弹窗必须完整展示模型的思考/推理内容，禁止屏蔽或裁剪。
            说明：processingStreamLine 直接承载流式 reasoning/thinking/analysis 文本，不做过滤。 */}
        {/* Processing Status - Liquid Glass Style */}
        {isProcessing && (
           <div className="absolute bottom-full mb-2 left-0 right-0 flex justify-center pointer-events-none">
             <div className="bg-white/85 backdrop-blur-xl border border-white/60 px-4 py-2 rounded-2xl">
                <div className="flex items-center gap-2.5">
                  <Loader2 size={18} className="text-purple-600 animate-spin" />
                  <span className="text-sm font-medium text-stone-800">
                    灵记{getProcessingText()}...
                  </span>
                </div>
                <div
                  ref={streamBoxRef}
                  className="mt-2 px-3 py-2 bg-white/85 border border-white/60 rounded-md font-mono text-[12px] text-stone-700 w-[520px] max-w-[90vw] h-16 overflow-y-auto overflow-x-hidden whitespace-pre-wrap break-words no-scrollbar"
                >
                  {processingStreamLine || ''}
                </div>
              </div>
            </div>
         )}
        {!isProcessing && qaResult && (
           <div className="absolute bottom-full mb-3 left-0 right-0 flex justify-center">
             <div className="bg-white/70 backdrop-blur-xl border border-stone-200 px-5 py-3 rounded-2xl shadow-[0_8px_32px_0_rgba(31,38,135,0.12)] w-[560px] max-w-[90vw]">
               <div className="flex items-center justify-between">
                 <span className="text-xs font-medium text-stone-500">灵记回复</span>
                 <button onClick={() => setQaResult(null)} className="p-1 text-stone-400 hover:text-stone-700">
                   <X size={14} />
                 </button>
               </div>
               <div className="mt-1 text-sm sm:text-base text-stone-700">
                 <span className="font-medium">问：</span>{qaResult.q}
               </div>
               <div ref={qaBoxRef} className="mt-2 px-3 py-2 bg-white/60 border border-white/50 rounded-md font-sans text-sm sm:text-base text-stone-800 max-h-[50vh] min-h-20 overflow-y-auto overflow-x-hidden whitespace-pre-wrap break-words">
                 {qaResult.a}
               </div>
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
              disabled={(activeTab === 'note' ? isProcessing : false) || !input.trim()}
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
