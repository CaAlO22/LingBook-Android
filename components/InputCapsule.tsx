import React, { useState, useEffect } from 'react';
import { Send, Sparkles, AlertCircle } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';
import { Subject } from '../types'; // Import Subject type

interface Props {
  activeTab: 'stream' | 'note';
  currentSubject: Subject | null; // Use Subject type
}

const InputCapsule: React.FC<Props> = ({ activeTab, currentSubject }) => {
  const [input, setInput] = useState('');
  const [similarityWarning, setSimilarityWarning] = useState<string | null>(null);
  const { 
    addFragment, 
    settings, 
    setIsProcessing, 
    updateAggregatedNote, 
    isProcessing,
    resetUnmergedFragmentsAndSetNewThreshold,
    subjects // Access subjects from store to get updated currentSubject
  } = useStore();

  const currentSubjectFromStore = subjects.find(s => s.id === currentSubject?.id);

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
    if (!input.trim() || isProcessing || !currentSubject) return; // Ensure currentSubject exists

    const text = input.trim();
    setInput('');
    setSimilarityWarning(null);

    if (activeTab === 'stream') {
      // 1. Add to local list and check if merge is needed
      const shouldPerformBatchMerge = addFragment(text);
      
      if (shouldPerformBatchMerge) {
        // Retrieve the latest unmerged fragments for the current subject
        const latestCurrentSubject = subjects.find(s => s.id === currentSubject.id);
        if (!latestCurrentSubject) return;

        // 2. Trigger Background Merge
        setIsProcessing(true);
        try {
          const updatedNote = await LLMService.mergeFragment(
            latestCurrentSubject.aggregatedNote,
            latestCurrentSubject.unmergedFragments, // Pass the array of unmerged fragments
            settings
          );
          updateAggregatedNote(updatedNote);
          resetUnmergedFragmentsAndSetNewThreshold(currentSubject.id); // Reset after successful merge
        } catch (error) {
          alert("AI 处理失败：" + (error instanceof Error ? error.message : "未知错误"));
        } finally {
          setIsProcessing(false);
        }
      }
      // If not performing a batch merge, nothing else to do for stream mode for now.
    } else {
      // Chat mode
      setIsProcessing(true);
      try {
         const answer = await LLMService.chatWithNote(currentSubject.aggregatedNote, text, settings);
         // For now, let's append the Q&A to the note so the user sees it.
         const qaBlock = `\n\n---\n**问：** ${text}\n\n**答：** ${answer}\n---`;
         updateAggregatedNote(currentSubject.aggregatedNote + qaBlock);
         
      } catch (error) {
        alert("AI 助手失败：" + String(error));
      } finally {
        setIsProcessing(false);
      }
    }
  };

  return (
    <div className="fixed bottom-6 left-0 right-0 flex justify-center px-4 z-40">
      <div className="relative w-full max-w-2xl">
        {similarityWarning && (
          <div className="absolute -top-10 left-0 right-0 flex justify-center">
            <div className="bg-orange-100 text-orange-800 text-xs px-3 py-1 rounded-full flex items-center shadow-sm animate-bounce">
              <AlertCircle size={12} className="mr-1" />
              {similarityWarning}
            </div>
          </div>
        )}

        <form 
          onSubmit={handleSubmit}
          className="bg-white/80 backdrop-blur-md border border-stone-200 shadow-xl rounded-full p-2 flex items-center transition-all focus-within:ring-2 focus-within:ring-stone-400 focus-within:bg-white"
        >
          <div className="pl-4 pr-2 text-stone-400">
            {activeTab === 'stream' ? <Sparkles size={18} /> : <Sparkles size={18} className="text-purple-500" />}
          </div>
          <input
            type="text"
            value={input}
            onChange={(e) => setInput(e.target.value)}
            placeholder={activeTab === 'stream' ? "输入知识片段..." : "询问您的 AI 助手..."}
            className="flex-1 bg-transparent border-none focus:outline-none text-stone-800 placeholder-stone-400 text-sm"
          />
          <button 
            type="submit"
            disabled={isProcessing || !input.trim()}
            className={`p-2 rounded-full transition-colors ${
              input.trim() ? 'bg-stone-800 text-white' : 'bg-stone-100 text-stone-300'
            }`}
          >
            <Send size={16} />
          </button>
        </form>
        {isProcessing && (
           <div className="absolute -bottom-6 left-0 right-0 text-center text-[10px] text-stone-400 animate-pulse">
             {activeTab === 'stream' ? '正在合并知识...' : '正在思考...'}
           </div>
        )}
      </div>
    </div>
  );
};

export default InputCapsule;