import React, { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import { Edit2, Eye, List, Play } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';

interface Props {
  content: string;
}

const NoteView: React.FC<Props> = ({ content }) => {
  const [isEditing, setIsEditing] = useState(false);
  const [localContent, setLocalContent] = useState(content);
  const [isTocOpen, setIsTocOpen] = useState(false);
  const { updateAggregatedNote, updateStudyPlan, settings, setIsProcessing } = useStore();

  // Sync props to state if not editing
  React.useEffect(() => {
    if (!isEditing) setLocalContent(content);
  }, [content, isEditing]);

  const handleSave = () => {
    updateAggregatedNote(localContent);
    setIsEditing(false);
  };

  const handleGeneratePlan = async () => {
    if (!confirm("AI 将根据当前笔记内容为您生成一份专属学习计划，确定吗？")) return;
    setIsProcessing(true);
    try {
      const plan = await LLMService.generateStudyPlan(content, settings);
      updateStudyPlan(plan);
      // Append the plan to the note for visibility
      updateAggregatedNote(content + "\n\n---\n\n# 📅 智能学习计划\n" + plan);
      alert("学习计划已生成并添加到笔记末尾！");
    } catch (e) {
      alert("生成计划失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
      setIsProcessing(false);
    }
  };

  // Extract H2 headers for TOC
  const headings = content.match(/^##\s.+/gm)?.map(h => h.replace('## ', '')) || [];

  return (
    <div className="relative h-full pb-32">
      {/* Toolbar */}
      <div className="sticky top-0 z-30 bg-paper/95 backdrop-blur-sm border-b border-stone-100 px-4 py-3 flex justify-between items-center shadow-sm">
        <div className="flex gap-3">
           <button 
            onClick={() => setIsTocOpen(!isTocOpen)}
            className="flex items-center gap-1.5 px-3 py-1.5 text-stone-600 hover:bg-stone-100 rounded-lg transition-colors relative"
            title="查看目录"
           >
             <List size={16} />
             <span className="text-sm font-medium">目录</span>
             {headings.length > 0 && <span className="absolute top-1 right-1 w-2 h-2 bg-orange-400 rounded-full"></span>}
           </button>
           
           <button 
            onClick={handleGeneratePlan}
            className="flex items-center gap-1.5 px-3 py-1.5 text-stone-600 hover:bg-stone-100 rounded-lg transition-colors"
            title="AI 生成学习计划"
           >
             <Play size={16} />
             <span className="text-sm font-medium">生成计划</span>
           </button>
        </div>

        <button
          onClick={() => isEditing ? handleSave() : setIsEditing(true)}
          className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm ${
            isEditing 
              ? 'bg-stone-800 text-white hover:bg-stone-700' 
              : 'bg-white border border-stone-200 text-stone-600 hover:bg-stone-50'
          }`}
        >
          {isEditing ? (
            <>
              <Eye size={16} />
              <span>完成</span>
            </>
          ) : (
            <>
              <Edit2 size={16} />
              <span>编辑</span>
            </>
          )}
        </button>
      </div>

      {/* TOC Drawer */}
      {isTocOpen && (
        <div className="absolute top-14 left-4 z-40 bg-white shadow-xl border border-stone-100 rounded-lg p-4 w-64 animate-in fade-in slide-in-from-top-2">
          <div className="flex justify-between items-center mb-3">
            <h4 className="text-xs font-bold text-stone-400 uppercase tracking-wider">大纲导航</h4>
          </div>
          {headings.length === 0 ? (
            <p className="text-sm text-stone-400 italic">笔记中暂无二级标题 (##)</p>
          ) : (
            <ul className="space-y-2 max-h-60 overflow-y-auto no-scrollbar">
              {headings.map((h, i) => (
                <li key={i}>
                  <button 
                    onClick={() => {
                        // In a real implementation, we would scroll to the element
                        setIsTocOpen(false);
                    }} 
                    className="text-sm text-stone-700 hover:text-stone-900 hover:bg-stone-50 p-1 rounded block w-full text-left truncate"
                  >
                    {h}
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

      {/* Editor / Preview */}
      <div className="px-6 py-6 max-w-2xl mx-auto min-h-[50vh]">
        {isEditing ? (
          <textarea
            value={localContent}
            onChange={(e) => setLocalContent(e.target.value)}
            className="w-full h-[65vh] p-4 bg-white border border-stone-200 rounded-lg focus:ring-2 focus:ring-stone-200 focus:outline-none font-mono text-sm resize-none leading-relaxed shadow-inner"
            placeholder="在此处输入 Markdown 内容..."
          />
        ) : (
          <article className="prose prose-stone prose-sm sm:prose-base max-w-none prose-headings:font-serif prose-headings:font-bold prose-p:leading-relaxed prose-li:marker:text-stone-400">
            <ReactMarkdown>{content}</ReactMarkdown>
          </article>
        )}
      </div>
    </div>
  );
};

export default NoteView;