import React, { useState, useEffect } from 'react';
import { motion, AnimatePresence } from 'framer-motion';
import { Sparkles, BookOpen, Edit2, Eye, List, Play, Wand2, Calendar } from 'lucide-react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Subject } from '../types';
import Header from './Header';
import FragmentView from './FragmentView';
import InputCapsule from './InputCapsule';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';

interface Props {
  subject: Subject;
  onBack: () => void;
  onOpenSettings: () => void;
}

type TabType = 'stream' | 'note' | 'plan';

// Helper to generate consistent IDs for headers
const generateId = (text: string) => {
  return text
    .toString()
    .replace(/\*\*/g, '') // Remove bold markers if present in raw text
    .replace(/[^\w\u4e00-\u9fa5\s-]/g, '') // Keep alphanumerics, Chinese, spaces, hyphens
    .trim()
    .toLowerCase()
    .replace(/\s+/g, '-');
};

// Helper to extract text from React children (simple version)
const getTextFromChildren = (children: React.ReactNode): string => {
  if (typeof children === 'string') return children;
  if (Array.isArray(children)) return children.map(getTextFromChildren).join('');
  if (typeof children === 'object' && children !== null && 'props' in children) {
    return getTextFromChildren((children as any).props.children);
  }
  return '';
};

const SubjectDetail: React.FC<Props> = ({ subject, onBack, onOpenSettings }) => {
  // Use a tuple state to track tab and direction simultaneously to fix animation direction bug
  const [tabState, setTabState] = useState<{ current: TabType; direction: number }>({
    current: 'stream',
    direction: 0,
  });
  
  const activeTab = tabState.current;
  const direction = tabState.direction;

  const [searchQuery, setSearchQuery] = useState('');
  
  // Note View State
  const [isEditing, setIsEditing] = useState(false);
  const [localContent, setLocalContent] = useState(subject.aggregatedNote);
  const [isTocOpen, setIsTocOpen] = useState(false);

  const { 
    updateAggregatedNote, 
    updateStudyPlan, 
    settings, 
    setIsProcessing,
    completeBatchMerge
  } = useStore();

  const unmergedCount = subject.unmergedFragments?.length || 0;

  // Sync local content when subject changes and not editing
  useEffect(() => {
    if (!isEditing) setLocalContent(subject.aggregatedNote);
  }, [subject.aggregatedNote, isEditing]);

  const handleExport = () => {
    // Use text/plain to prevent browser from appending .json
    const blob = new Blob([JSON.stringify(subject, null, 2)], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    
    const a = document.createElement('a');
    a.href = url;
    a.download = `${subject.title}.ling`; // Browser will respect this extension with text/plain or octet-stream
    document.body.appendChild(a);
    a.click();
    
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  };

  const handleSaveNote = () => {
    updateAggregatedNote(localContent);
    setIsEditing(false);
  };

  const handleGeneratePlan = async () => {
    setIsProcessing(true, "正在为您生成专属学习计划");
    try {
      const plan = await LLMService.generateStudyPlan(subject.aggregatedNote, settings);
      // Only update the study plan field, do NOT append to aggregatedNote
      updateStudyPlan(plan);
    } catch (e) {
      alert("生成计划失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
      setIsProcessing(false);
    }
  };

  const handleOrganize = async () => {
    try {
        if (unmergedCount > 0) {
             setIsProcessing(true, "正在整理并合并新碎片");
             // Fix: Capture fragments before async operation
             const fragmentsToMerge = subject.unmergedFragments;
             
             const updatedNote = await LLMService.mergeFragment(
                subject.aggregatedNote,
                fragmentsToMerge,
                settings
             );
             updateAggregatedNote(updatedNote);
             
             // Fix: Use completeBatchMerge with IDs to safely clear them
             completeBatchMerge(subject.id, fragmentsToMerge.map(f => f.id));
        } else {
             setIsProcessing(true, "正在基于全量碎片重构笔记");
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

  // Helper to highlight text in markdown safely
  const getHighlightedContent = (content: string, query: string) => {
    if (!content) return "";
    if (!query.trim()) return content;
    
    try {
      // Escape regex special characters
      const safeQuery = query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const regex = new RegExp(`(${safeQuery})`, 'gi');
      
      // We use ** to bold the matching text as a simple highlight mechanism compatible with Markdown
      // Note: This matches plain text. It avoids complexity of HTML replacement in react-markdown.
      return content.replace(regex, '**$1**');
    } catch (e) {
      return content;
    }
  };

  // 1. Filter Fragments based on search
  const filteredFragments = subject.fragments.filter(f => 
    f.content.toLowerCase().includes(searchQuery.toLowerCase())
  );

  // 2. Prepare Display Content for Note (Highlighting)
  const displayNoteContent = isEditing 
    ? localContent 
    : getHighlightedContent(subject.aggregatedNote, searchQuery);

  // 3. Prepare Display Content for Plan (Highlighting)
  const displayPlanContent = getHighlightedContent(subject.studyPlan, searchQuery);

  // Extract H2 and H3 headers for TOC
  const headings = React.useMemo(() => {
    const regex = /^(#{2,3})\s+(.+)$/gm;
    const results = [];
    let match;
    while ((match = regex.exec(subject.aggregatedNote)) !== null) {
      const level = match[1].length; // 2 or 3
      const text = match[2];
      results.push({
        level,
        text,
        id: generateId(text)
      });
    }
    return results;
  }, [subject.aggregatedNote]);

  const scrollToHeading = (id: string) => {
    const element = document.getElementById(id);
    if (element) {
      element.scrollIntoView({ behavior: 'smooth', block: 'start' });
      setIsTocOpen(false);
    }
  };

  // Tab Definitions
  const tabs: TabType[] = ['stream', 'note', 'plan'];

  // Handle Tab Change with explicit direction calculation
  const setTab = (newTab: TabType) => {
    if (newTab === activeTab) return;
    const currentIndex = tabs.indexOf(activeTab);
    const newIndex = tabs.indexOf(newTab);
    const newDirection = newIndex > currentIndex ? 1 : -1;
    setTabState({ current: newTab, direction: newDirection });
  };

  // Framer Motion Variants
  const variants = {
    enter: (direction: number) => ({
      x: direction > 0 ? "100%" : "-100%",
      opacity: 0
    }),
    center: {
      zIndex: 1,
      x: 0,
      opacity: 1
    },
    exit: (direction: number) => ({
      zIndex: 0,
      x: direction < 0 ? "100%" : "-100%",
      opacity: 0
    })
  };

  const swipeConfidenceThreshold = 10000;
  const swipePower = (offset: number, velocity: number) => {
    return Math.abs(offset) * velocity;
  };

  const paginate = (newDirection: number) => {
    const currentIndex = tabs.indexOf(activeTab);
    const nextIndex = currentIndex + newDirection;

    if (nextIndex >= 0 && nextIndex < tabs.length) {
      setTabState({ current: tabs[nextIndex], direction: newDirection });
    }
  };

  return (
    <div className="flex-1 flex flex-col h-full relative overflow-hidden">
      <Header 
        title={subject.title}
        onBack={onBack}
        onExport={handleExport}
        onOpenSettings={onOpenSettings}
        searchQuery={searchQuery}
        setSearchQuery={setSearchQuery}
      />

      {/* Tab Switcher */}
      <div className="flex justify-center py-2 bg-paper/50 backdrop-blur z-20 border-b border-stone-50 overflow-x-auto no-scrollbar">
        <div className="flex bg-stone-100/50 p-1 rounded-full flex-nowrap shrink-0">
          <button
            onClick={() => setTab('stream')}
            className={`px-3 sm:px-4 py-1.5 rounded-full text-xs sm:text-sm font-medium transition-all whitespace-nowrap ${
              activeTab === 'stream' 
                ? 'bg-white text-stone-800 shadow-sm' 
                : 'text-stone-500 hover:text-stone-700'
            }`}
          >
            <div className="flex items-center gap-1.5 sm:gap-2">
              <Sparkles size={14} />
              <span>知识碎片</span>
              {searchQuery && activeTab === 'stream' && (
                <span className="bg-stone-200 px-1.5 rounded-full text-[10px]">{filteredFragments.length}</span>
              )}
            </div>
          </button>
          <button
            onClick={() => setTab('note')}
            className={`px-3 sm:px-4 py-1.5 rounded-full text-xs sm:text-sm font-medium transition-all whitespace-nowrap ${
              activeTab === 'note' 
                ? 'bg-white text-stone-800 shadow-sm' 
                : 'text-stone-500 hover:text-stone-700'
            }`}
          >
            <div className="flex items-center gap-1.5 sm:gap-2">
              <BookOpen size={14} />
              <span>AI笔记</span>
            </div>
          </button>
          <button
            onClick={() => setTab('plan')}
            className={`px-3 sm:px-4 py-1.5 rounded-full text-xs sm:text-sm font-medium transition-all whitespace-nowrap ${
              activeTab === 'plan' 
                ? 'bg-white text-stone-800 shadow-sm' 
                : 'text-stone-500 hover:text-stone-700'
            }`}
          >
            <div className="flex items-center gap-1.5 sm:gap-2">
              <Calendar size={14} />
              <span>学习计划</span>
            </div>
          </button>
        </div>
      </div>

      {/* Content Area */}
      <div className="flex-1 relative overflow-hidden">
        <AnimatePresence initial={false} custom={direction} mode="popLayout">
          <motion.div
            key={activeTab}
            custom={direction}
            variants={variants}
            initial="enter"
            animate="center"
            exit="exit"
            transition={{
              x: { type: "spring", stiffness: 300, damping: 30 },
              opacity: { duration: 0.2 }
            }}
            className="absolute inset-0 overflow-y-auto no-scrollbar"
            drag={activeTab === 'note' && isEditing ? false : "x"}
            dragConstraints={{ left: 0, right: 0 }}
            dragElastic={1}
            onDragEnd={(e, { offset, velocity }) => {
              if (activeTab === 'note' && isEditing) return;
              const swipe = swipePower(offset.x, velocity.x);
              if (swipe < -swipeConfidenceThreshold) {
                paginate(1);
              } else if (swipe > swipeConfidenceThreshold) {
                paginate(-1);
              }
            }}
          >
            {activeTab === 'stream' && (
              <FragmentView fragments={filteredFragments} />
            )}

            {activeTab === 'note' && (
              <div className="relative min-h-full pb-48">
                {/* Note Toolbar */}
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
                  </div>

                  <button
                    onClick={() => isEditing ? handleSaveNote() : setIsEditing(true)}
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

                  {/* TOC Drawer - Moved inside sticky toolbar to anchor it correctly */}
                  {isTocOpen && (
                    <div className="absolute top-full left-4 mt-2 z-40 bg-white shadow-xl border border-stone-100 rounded-lg p-4 w-64 animate-in fade-in slide-in-from-top-2 max-h-[60vh] flex flex-col">
                      <div className="flex justify-between items-center mb-3">
                        <h4 className="text-xs font-bold text-stone-400 uppercase tracking-wider">大纲导航</h4>
                      </div>
                      {headings.length === 0 ? (
                        <p className="text-sm text-stone-400 italic">笔记中暂无标题 (## 或 ###)</p>
                      ) : (
                        <ul className="space-y-1 overflow-y-auto no-scrollbar flex-1">
                          {headings.map((h, i) => (
                            <li key={i}>
                              <button 
                                onClick={() => scrollToHeading(h.id)} 
                                className={`text-sm hover:text-stone-900 hover:bg-stone-50 p-1.5 rounded block w-full text-left truncate transition-colors ${
                                  h.level === 2 ? 'text-stone-700 font-medium' : 'text-stone-500 pl-4'
                                }`}
                              >
                                {h.text}
                              </button>
                            </li>
                          ))}
                        </ul>
                      )}
                    </div>
                  )}
                </div>

                {/* Editor / Markdown Preview */}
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
                      <ReactMarkdown
                        remarkPlugins={[remarkGfm]}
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
                        {displayNoteContent}
                      </ReactMarkdown>
                    </article>
                  )}
                </div>
              </div>
            )}

            {activeTab === 'plan' && (
              <div className="relative min-h-full pb-48">
                 {/* Plan Toolbar */}
                 <div className="sticky top-0 z-30 bg-paper/95 backdrop-blur-sm border-b border-stone-100 px-4 py-3 flex justify-end items-center shadow-sm">
                    <button 
                      onClick={handleGeneratePlan}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-white border border-stone-200 text-stone-600 hover:bg-stone-50 rounded-lg transition-colors flex-shrink-0 shadow-sm"
                      title="AI 生成/更新学习计划"
                    >
                      <Play size={16} />
                      <span className="text-sm font-medium">
                        {subject.studyPlan ? "重新生成计划" : "生成学习计划"}
                      </span>
                    </button>
                 </div>

                 {/* Plan Content */}
                 <div className="px-6 py-6 max-w-2xl mx-auto min-h-[50vh]">
                    {!subject.studyPlan ? (
                       <div className="flex flex-col items-center justify-center py-20 text-stone-400">
                          <Calendar size={48} className="mb-4 opacity-20" />
                          <p className="mb-4">暂无学习计划</p>
                          <button 
                            onClick={handleGeneratePlan}
                            className="text-sm bg-stone-800 text-white px-4 py-2 rounded-lg hover:bg-stone-700 transition-colors"
                          >
                            立即生成
                          </button>
                       </div>
                    ) : (
                      <article className="prose prose-stone prose-sm sm:prose-base max-w-none prose-headings:font-serif prose-headings:font-bold prose-p:leading-relaxed prose-li:marker:text-stone-400">
                        <ReactMarkdown remarkPlugins={[remarkGfm]}>{displayPlanContent}</ReactMarkdown>
                      </article>
                    )}
                 </div>
              </div>
            )}

          </motion.div>
        </AnimatePresence>
      </div>

      {/* Input Capsule */}
      <InputCapsule activeTab={activeTab} currentSubject={subject} />
    </div>
  );
};

export default SubjectDetail;
