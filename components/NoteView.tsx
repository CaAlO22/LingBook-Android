
import React, { useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import rehypeSanitize from 'rehype-sanitize';
import { Edit2, Eye, List, Play, Wand2 } from 'lucide-react';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';
import { Subject } from '../types';

interface Props {
  subject: Subject;
}

const generateId = (text: string) => {
  return text
    .toString()
    .replace(/\*\*/g, '')
    .replace(/[^\w\u4e00-\u9fa5\s-]/g, '')
    .trim()
    .toLowerCase()
    .replace(/\s+/g, '-');
};

const getTextFromChildren = (children: React.ReactNode): string => {
  if (typeof children === 'string') return children;
  if (Array.isArray(children)) return children.map(getTextFromChildren).join('');
  if (typeof children === 'object' && children !== null && 'props' in children) {
    return getTextFromChildren((children as any).props.children);
  }
  return '';
};

const NoteView: React.FC<Props> = ({ subject }) => {
  const content = subject.aggregatedNote;
  const [isEditing, setIsEditing] = useState(false);
  const [localContent, setLocalContent] = useState(content);
  const [isTocOpen, setIsTocOpen] = useState(false);
  
  const { 
    updateAggregatedNote, 
    updateStudyPlan, 
    settings, 
    setIsProcessing,
    completeBatchMerge
  } = useStore();

  const unmergedCount = subject.unmergedFragments?.length || 0;

  // Sync props to state if not editing
  React.useEffect(() => {
    if (!isEditing) setLocalContent(content);
  }, [content, isEditing]);

  const handleSave = () => {
    updateAggregatedNote(localContent);
    setIsEditing(false);
  };

  const handleGeneratePlan = async () => {
    // 移除 confirm 以防止在某些环境中被阻塞
    setIsProcessing(true, "正在为您生成专属学习计划");
    try {
      const plan = await LLMService.generateStudyPlan(content, settings);
      updateStudyPlan(plan);
      // Append the plan to the note for visibility
      updateAggregatedNote(content + "\n\n---\n\n# 📅 智能学习计划\n" + plan);
    } catch (e) {
      alert("生成计划失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
      setIsProcessing(false);
    }
  };

  const handleOrganize = async () => {
    if (!subject) {
      alert("错误：未找到当前主题数据");
      return;
    }
    
    try {
        if (unmergedCount > 0) {
             // Merge pending fragments
             setIsProcessing(true, "正在整理并合并新碎片");
             // Capture fragments BEFORE async call
             const fragmentsToMerge = subject.unmergedFragments;
             const updatedNote = await LLMService.mergeFragment(
                subject.aggregatedNote,
                fragmentsToMerge,
                settings
             );
             updateAggregatedNote(updatedNote);
             // Use completeBatchMerge to safely remove only the processed fragments
             completeBatchMerge(subject.id, fragmentsToMerge.map(f => f.id));
        } else {
             // Refine existing note structure using ALL fragments
             setIsProcessing(true, "正在基于全量碎片编织知识");
             const refinedNote = await LLMService.refineNote(
                 subject.fragments, 
                 subject.aggregatedNote, 
                 settings
             );
             updateAggregatedNote(refinedNote);
        }
    } catch (e) {
        alert("整理失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
        setIsProcessing(false);
    }
  };

  const headings = React.useMemo(() => {
    const regex = /^(#{2,3})\s+(.+)$/gm;
    const results: { level: number; text: string; id: string }[] = [];
    let match;
    while ((match = regex.exec(content)) !== null) {
      const level = match[1].length;
      const text = match[2];
      results.push({ level, text, id: generateId(text) });
    }
    return results;
  }, [content]);

  const scrollToHeading = (id: string) => {
    const el = document.getElementById(id);
    if (el) {
      el.scrollIntoView({ behavior: 'smooth', block: 'start' });
      setIsTocOpen(false);
    }
  };

  return (
    <div className="relative h-full pb-32">
      {/* Toolbar */}
      <div className="sticky top-0 z-30 bg-paper/95 backdrop-blur-sm border-b border-stone-100 px-4 py-3 flex justify-between items-center shadow-sm">
        <div className="flex gap-3 overflow-x-auto no-scrollbar">
           <button 
            onClick={() => setIsTocOpen(!isTocOpen)}
            className="flex items-center gap-1.5 px-3 py-1.5 text-stone-600 hover:bg-stone-100 rounded-lg transition-colors relative flex-shrink-0"
            title="查看目录"
           >
             <List size={16} />
             <span className="text-sm font-medium">目录</span>
             {headings.length > 0 && <span className="absolute top-1 right-1 w-2 h-2 bg-orange-400 rounded-full"></span>}
           </button>
           
           <button 
             onClick={handleOrganize}
             className="flex items-center gap-1.5 px-3 py-1.5 text-stone-600 hover:bg-stone-100 rounded-lg transition-colors flex-shrink-0"
             title={unmergedCount > 0 ? `合并 ${unmergedCount} 个新片段` : "基于所有碎片重构笔记"}
           >
             <Wand2 size={16} className={unmergedCount > 0 ? "text-purple-600 animate-pulse" : ""} />
             <span className={`text-sm font-medium ${unmergedCount > 0 ? "text-purple-600" : ""}`}>
                {unmergedCount > 0 ? `整理 (${unmergedCount})` : "优化"}
             </span>
           </button>

           <button 
            onClick={handleGeneratePlan}
            className="flex items-center gap-1.5 px-3 py-1.5 text-stone-600 hover:bg-stone-100 rounded-lg transition-colors flex-shrink-0"
            title="AI 生成学习计划"
           >
             <Play size={16} />
             <span className="text-sm font-medium">生成计划</span>
           </button>
        </div>

        <button
          onClick={() => isEditing ? handleSave() : setIsEditing(true)}
          className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 ${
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
                    onClick={() => scrollToHeading(h.id)}
                    className={`text-sm hover:text-stone-900 hover:bg-stone-50 p-1 rounded block w-full text-left truncate ${h.level === 2 ? 'text-stone-700 font-medium' : 'text-stone-500 pl-4'}`}
                  >
                    {h.text}
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

      {/* Editor / Preview */}
      <div className="px-6 py-6 mx-auto min-h-[50vh] max-w-[92vw] sm:max-w-[88vw] md:max-w-3xl lg:max-w-4xl xl:max-w-5xl">
        {isEditing ? (
          <textarea
            value={localContent}
            onChange={(e) => setLocalContent(e.target.value)}
            className="w-full h-[65vh] p-4 bg-white border border-stone-200 rounded-lg focus:ring-2 focus:ring-stone-200 focus:outline-none font-mono text-sm resize-none leading-relaxed shadow-inner"
            placeholder="在此处输入 Markdown 内容..."
          />
        ) : (
          <article className="prose prose-stone prose-sm sm:prose-base max-w-none prose-headings:font-serif prose-headings:font-bold prose-p:leading-relaxed prose-li:marker:text-stone-400">
            <ReactMarkdown
              remarkPlugins={[remarkGfm]}
              rehypePlugins={[rehypeRaw, rehypeSanitize]}
              components={{
                h2: ({ children, ...props }) => {
                  const id = generateId(getTextFromChildren(children));
                  return <h2 id={id} className="scroll-mt-[20vh]" {...props}>{children}</h2>;
                },
                h3: ({ children, ...props }) => {
                  const id = generateId(getTextFromChildren(children));
                  return <h3 id={id} className="scroll-mt-[20vh]" {...props}>{children}</h3>;
                }
              }}
            >
              {content}
            </ReactMarkdown>
          </article>
        )}
      </div>
    </div>
  );
};

export default NoteView;
