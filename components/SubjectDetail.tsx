import React, { useState, useEffect, useRef } from 'react';
import { motion, AnimatePresence } from 'framer-motion';
import html2canvas from 'html2canvas';
import { jsPDF } from 'jspdf';
import { Sparkles, BookOpen, List, Play, Wand2, Calendar } from 'lucide-react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Subject } from '../types';
import Header from './Header';
import FragmentView from './FragmentView';
import InputCapsule from './InputCapsule';
import InputDialog from './InputDialog';
import NoteActions from './NoteActions';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';
import { saveFileTextViaPlus, saveFileBase64ViaPlus } from '../services/nativeFile';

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
  const [isModalOpen, setIsModalOpen] = useState(false);

  const { 
    updateAggregatedNote, 
    updateStudyPlan, 
    settings, 
    setIsProcessing,
    completeBatchMerge,
    rollbackAggregatedNote
  } = useStore();

  const unmergedCount = subject.unmergedFragments?.length || 0;
  const [organizePromptOpen, setOrganizePromptOpen] = useState(false);
  const longPressTimerRef = useRef<number | null>(null);
  const longPressTriggeredRef = useRef(false);
  const noteArticleRef = useRef<HTMLDivElement>(null);
  const editorRef = useRef<HTMLTextAreaElement>(null);
  const [pendingScrollId, setPendingScrollId] = useState<string | null>(null);

  // Sync local content when subject changes and not editing
  useEffect(() => {
    if (!isEditing) setLocalContent(subject.aggregatedNote);
  }, [subject.aggregatedNote, isEditing]);

  const handleExport = async () => {
    const anyWindow = window as any;
    const text = JSON.stringify(subject, null, 2);
    if (anyWindow.plus) {
      try {
        await saveFileTextViaPlus(`${subject.title}.ling`, text, 'application/octet-stream');
        alert('已导出笔记');
        return;
      } catch (e: any) {
        alert('导出失败: ' + (e?.message || String(e)));
        return;
      }
    }
    const blob = new Blob([text], { type: 'application/octet-stream' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${subject.title}.ling`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  };

  const handleSaveNote = () => {
    let caret = 0;
    if (editorRef.current) {
      try {
        caret = editorRef.current.selectionStart || 0;
      } catch {}
    }
    let lastId: string | null = null;
    const regex = /^(#{2,3})\s+(.+)$/gm;
    let m: RegExpExecArray | null;
    while ((m = regex.exec(localContent)) !== null) {
      const idx = (m as any).index as number;
      if (idx <= caret) {
        lastId = generateId(m[2]);
      } else {
        break;
      }
    }
    if (lastId) setPendingScrollId(lastId);
    updateAggregatedNote(localContent);
    setIsEditing(false);
  };

  const handleExportPDF = () => {
    if (isEditing) {
      alert('请先点击“完成”退出编辑再导出 PDF');
      return;
    }
    const el = noteArticleRef.current;
    if (!el) return;
    const scale = Math.min(2, Math.max(1.5, window.devicePixelRatio || 1));
    html2canvas(el, { scale, useCORS: true, backgroundColor: '#ffffff' }).then(async (canvas) => {
      const imgData = canvas.toDataURL('image/png');
      const pdf = new jsPDF('p', 'mm', 'a4');
      const pageWidth = 210;
      const pageHeight = 297;
      const imgWidth = pageWidth;
      const imgHeight = canvas.height * imgWidth / canvas.width;
      let heightLeft = imgHeight;
      let position = 0;
      pdf.addImage(imgData, 'PNG', 0, position, imgWidth, imgHeight);
      heightLeft -= pageHeight;
      while (heightLeft > 0) {
        position = position - pageHeight;
        pdf.addPage();
        pdf.addImage(imgData, 'PNG', 0, position, imgWidth, imgHeight);
        heightLeft -= pageHeight;
      }
      const anyWindow = window as any;
      if (anyWindow.plus) {
        const dataUri = pdf.output('datauristring');
        const b64 = String(dataUri).split(',')[1] || '';
        try {
          await saveFileBase64ViaPlus(`${subject.title}.pdf`, b64, 'application/pdf');
          alert('已保存 PDF');
        } catch (e: any) {
          alert('保存失败: ' + (e?.message || String(e)));
        }
      } else {
        pdf.save(`${subject.title}.pdf`);
      }
    }).catch(() => {
      alert('导出失败');
    });
  };

  const handleGeneratePlan = async () => {
    setIsProcessing(true, "正在为您生成专属学习计划");
    try {
      let acc = '';
      const plan = await LLMService.streamGenerateStudyPlan(subject.aggregatedNote, settings, (t) => {
        acc += t;
        useStore.getState().setProcessingStream(acc);
      });
      updateStudyPlan(plan);
    } catch (e) {
      alert("生成计划失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
      setIsProcessing(false);
    }
  };

  const handleOrganize = async () => {
    if (useStore.getState().isProcessing) return;
    try {
        if (unmergedCount > 0) {
             setIsProcessing(true, "正在整理并合并新碎片");
             // Fix: Capture fragments before async operation
             const fragmentsToMerge = subject.unmergedFragments;
             
             let acc = '';
             const updatedNote = await LLMService.streamMergeFragment(
                subject.aggregatedNote,
                fragmentsToMerge,
                settings,
                (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
             );
             updateAggregatedNote(updatedNote);
             
             // Fix: Use completeBatchMerge with IDs to safely clear them
             completeBatchMerge(subject.id, fragmentsToMerge.map(f => f.id));
        } else {
             setIsProcessing(true, "正在基于全量碎片重构笔记");
             let acc = '';
             const refinedNote = await LLMService.streamRefineNote(
                 subject.fragments, 
                 subject.aggregatedNote, 
                 settings,
                (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
              );
             updateAggregatedNote(refinedNote);
        }
    } catch (e) {
        alert("整理失败: " + (e instanceof Error ? e.message : String(e)));
    } finally {
        setIsProcessing(false);
    }
  };

  const handleOrganizeWithHint = async (hint: string) => {
    try {
        setOrganizePromptOpen(false);
        longPressTriggeredRef.current = false;
        if (unmergedCount > 0) {
             setIsProcessing(true, '正在整理并合并新碎片');
             const fragmentsToMerge = subject.unmergedFragments;
             let acc = '';
             const updatedNote = await LLMService.streamMergeFragment(
                subject.aggregatedNote,
                fragmentsToMerge,
                settings,
                (t) => { acc += t; useStore.getState().setProcessingStream(acc); },
                hint || undefined
             );
             updateAggregatedNote(updatedNote);
             completeBatchMerge(subject.id, fragmentsToMerge.map(f => f.id));
        } else {
             setIsProcessing(true, '正在基于全量碎片重构笔记');
             let acc = '';
             const refinedNote = await LLMService.streamRefineNote(
                 subject.fragments,
                 subject.aggregatedNote,
                 settings,
                 (t) => { acc += t; useStore.getState().setProcessingStream(acc); },
                 hint || undefined
             );
             updateAggregatedNote(refinedNote);
        }
    } catch (e) {
        alert('整理失败: ' + (e instanceof Error ? e.message : String(e)));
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
  const filteredFragments = React.useMemo(() => {
    const q = (searchQuery || '').trim().toLowerCase();
    if (!q) return subject.fragments;
    return subject.fragments.filter(f => f.content.toLowerCase().includes(q));
  }, [subject.fragments, searchQuery]);

  // 2. Prepare Display Content for Note (Highlighting)
  const displayNoteContent = isEditing 
    ? localContent 
    : getHighlightedContent(subject.aggregatedNote, (searchQuery || ''));

  // 3. Prepare Display Content for Plan (Highlighting)
  const displayPlanContent = getHighlightedContent(subject.studyPlan, (searchQuery || ''));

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
    const el = document.getElementById(id);
    if (!el) return;
    const findScrollParent = (node: HTMLElement | null): HTMLElement | null => {
      let cur: HTMLElement | null = node?.parentElement || null;
      while (cur) {
        const style = getComputedStyle(cur);
        const canScroll = /(auto|scroll|overlay)/.test(style.overflowY) || cur.scrollHeight > cur.clientHeight;
        if (canScroll) return cur;
        cur = cur.parentElement;
      }
      return document.scrollingElement as HTMLElement | null;
    };
    const parent = findScrollParent(el);
    if (parent) {
      const parentRect = parent.getBoundingClientRect();
      const elRect = el.getBoundingClientRect();
      const currentTop = parent.scrollTop;
      const targetTop = currentTop + (elRect.top - parentRect.top) - Math.round(window.innerHeight * 0.2);
      parent.scrollTo({ top: Math.max(0, targetTop), behavior: 'smooth' });
    } else {
      el.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }
    setIsTocOpen(false);
  };

  useEffect(() => {
    if (!isEditing && pendingScrollId) {
      scrollToHeading(pendingScrollId);
      setPendingScrollId(null);
    }
  }, [isEditing, pendingScrollId]);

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
            drag={isModalOpen || (activeTab === 'note' && isEditing) ? false : "x"}
            dragConstraints={{ left: 0, right: 0 }}
            dragElastic={1}
            
            onDragEnd={(e, { offset }) => {
              if (activeTab === 'note' && isEditing) return;
              const dx = offset?.x || 0;
              const dy = offset?.y || 0;
              const absDx = Math.abs(dx);
              const absDy = Math.abs(dy);
              const DIST_THRESHOLD = 320;
              const RATIO_THRESHOLD = 1.6; // require horizontal dominance

              if (absDx < DIST_THRESHOLD) return;
              if (absDx < absDy * RATIO_THRESHOLD) return;

              const distance = dx;
              if (activeTab === 'stream') {
                if (distance > 240) {
                  onBack();
                  return;
                }
                if (distance < -240) {
                  paginate(1);
                  return;
                }
              } else {
                if (distance > 240) {
                  paginate(-1);
                  return;
                }
                if (distance < -240) {
                  paginate(1);
                  return;
                }
              }
            }}
          >
            {activeTab === 'stream' && (
              <FragmentView 
                fragments={filteredFragments} 
                subjectId={subject.id}
                onModalOpenChange={setIsModalOpen}
              />
            )}

            {activeTab === 'note' && (
              <div className="relative min-h-full pb-48">
                {/* Note Toolbar */}
                <div className="sticky top-0 z-30 bg-paper/95 backdrop-blur-sm border-b border-stone-100 px-4 py-3 flex justify-between items-center shadow-sm">
                  <div className="flex gap-2 overflow-x-auto no-scrollbar">
                    <button 
                      onClick={() => setIsTocOpen(!isTocOpen)}
                      className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 bg-white border border-stone-200 text-stone-600 hover:bg-stone-50 relative"
                      title="查看目录"
                    >
                      <List size={16} />
                      <span className="text-sm font-medium">目录</span>
                    </button>
                    
                    <button 
                      onClick={() => {
                        if (longPressTriggeredRef.current) { longPressTriggeredRef.current = false; return; }
                        handleOrganize();
                      }}
                      onPointerDown={() => {
                        if (longPressTimerRef.current) window.clearTimeout(longPressTimerRef.current);
                        longPressTimerRef.current = window.setTimeout(() => { longPressTriggeredRef.current = true; setOrganizePromptOpen(true); }, 500);
                      }}
                      onPointerUp={() => { if (longPressTimerRef.current) { window.clearTimeout(longPressTimerRef.current); longPressTimerRef.current = null; } }}
                      onPointerLeave={() => { if (longPressTimerRef.current) { window.clearTimeout(longPressTimerRef.current); longPressTimerRef.current = null; } }}
                      className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 bg-white border border-stone-200 text-stone-600 hover:bg-stone-50"
                      title={unmergedCount > 0 ? `合并 ${unmergedCount} 个新片段` : "基于所有碎片重构笔记"}
                    >
                      <Wand2 size={16} className={unmergedCount > 0 ? "text-purple-600 animate-pulse" : ""} />
                      <span className={`${unmergedCount > 0 ? "text-purple-600" : ""}`}>
                          {unmergedCount > 0 ? `整理 (${unmergedCount})` : "优化"}
                      </span>
                    </button>
                  </div>

                  <NoteActions 
                    isEditing={isEditing}
                    onPrimaryClick={() => isEditing ? handleSaveNote() : setIsEditing(true)}
                    onExportPDF={handleExportPDF}
                    canRollback={!!subject.prevAggregatedNote}
                    onRollback={() => rollbackAggregatedNote()}
                  />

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

                {/* 移除全屏透明遮罩，避免拦截交互与外部手动删除导致的 DOM 不一致 */}

                {/* Editor / Markdown Preview */}
                <NoteContentBounce isEditing={isEditing}>
                  {isEditing ? (
                    <textarea
                      ref={editorRef}
                      value={localContent}
                      onChange={(e) => setLocalContent(e.target.value)}
                      className="w-full h-[65vh] p-4 bg-white border border-stone-200 rounded-lg focus:ring-2 focus:ring-stone-200 focus:outline-none font-mono text-sm resize-none leading-relaxed shadow-inner"
                      placeholder="在此处输入 Markdown 内容..."
                    />
                  ) : (
                    <article ref={noteArticleRef} className="prose prose-stone prose-sm sm:prose-base max-w-none prose-headings:font-serif prose-headings:font-bold prose-p:leading-relaxed prose-li:marker:text-stone-400">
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
                </NoteContentBounce>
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

                 {/* Plan Content with Bounce */}
                 <NoteContentBounce isEditing={false}>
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
                 </NoteContentBounce>
              </div>
            )}

          </motion.div>
        </AnimatePresence>
      </div>

      {/* Input Capsule */}
  <InputCapsule activeTab={activeTab} currentSubject={subject} />
  <InputDialog
    isOpen={organizePromptOpen}
    title="整理偏好"
    label="可选提示"
    defaultValue=""
    placeholder="例如：突出时间线；按主题分组；保留关键引文"
    confirmText="开始整理"
    cancelText="取消"
    allowEmpty
    onConfirm={(val) => handleOrganizeWithHint(val)}
    onCancel={() => { setOrganizePromptOpen(false); longPressTriggeredRef.current = false; }}
  />
    </div>
  );
};

export default SubjectDetail;

const NoteContentBounce: React.FC<{ isEditing: boolean; children: React.ReactNode }> = ({ isEditing, children }) => {
  const wrapRef = useRef<HTMLDivElement>(null);
  const startYRef = useRef<number | null>(null);
  const scrollElRef = useRef<HTMLElement | null>(null);
  const [offsetY, setOffsetY] = useState(0);
  const [animating, setAnimating] = useState(false);
  const wheelAnimatingRef = useRef(false);

  const findScrollParent = (el: HTMLElement | null): HTMLElement | null => {
    let node: HTMLElement | null = el?.parentElement;
    while (node) {
      const style = getComputedStyle(node);
      const canScroll = /(auto|scroll|overlay)/.test(style.overflowY) || node.scrollHeight > node.clientHeight;
      if (canScroll) return node;
      node = node.parentElement;
    }
    const docEl = document.scrollingElement as HTMLElement | null;
    return docEl;
  };

  const onTouchStart = (e: React.TouchEvent<HTMLDivElement>) => {
    if (isEditing) return;
    startYRef.current = e.touches[0].clientY;
    scrollElRef.current = findScrollParent(wrapRef.current);
    setAnimating(false);
  };

  const onTouchMove = (e: React.TouchEvent<HTMLDivElement>) => {
    if (isEditing) return;
    if (!scrollElRef.current || startYRef.current == null) return;
    const scrollEl = scrollElRef.current;
    const atTop = scrollEl.scrollTop <= 0;
    const atBottom = scrollEl.scrollTop + scrollEl.clientHeight >= scrollEl.scrollHeight - 1;
    const dy = e.touches[0].clientY - startYRef.current;
    if ((atTop && dy > 0) || (atBottom && dy < 0)) {
      const damped = Math.max(-60, Math.min(60, dy * 0.35));
      setOffsetY(damped);
      e.preventDefault();
    } else {
      setOffsetY(0);
    }
  };

  const onTouchEnd = () => {
    if (isEditing) return;
    if (offsetY !== 0) {
      setAnimating(true);
      setOffsetY(0);
      setTimeout(() => setAnimating(false), 180);
    }
    startYRef.current = null;
    scrollElRef.current = null;
  };

  const onWheel = (e: React.WheelEvent<HTMLDivElement>) => {
    if (isEditing) return;
    if (!scrollElRef.current) {
      scrollElRef.current = findScrollParent(wrapRef.current);
    }
    const scrollEl = scrollElRef.current;
    if (!scrollEl || wheelAnimatingRef.current) return;
    const atTop = scrollEl.scrollTop <= 0;
    const atBottom = scrollEl.scrollTop + scrollEl.clientHeight >= scrollEl.scrollHeight - 1;
    const dy = e.deltaY;
    if ((atTop && dy < 0) || (atBottom && dy > 0)) {
      const damped = Math.max(-40, Math.min(40, -dy * 0.2));
      wheelAnimatingRef.current = true;
      setOffsetY(damped);
      setTimeout(() => {
        setAnimating(true);
        setOffsetY(0);
        setTimeout(() => {
          setAnimating(false);
          wheelAnimatingRef.current = false;
        }, 180);
      }, 20);
      e.preventDefault();
    }
  };

  useEffect(() => {
    const handleGlobalUp = () => {
      if (isEditing) return;
      if (offsetY !== 0) {
        setAnimating(true);
        setOffsetY(0);
        setTimeout(() => setAnimating(false), 180);
      }
      startYRef.current = null;
      scrollElRef.current = null;
      wheelAnimatingRef.current = false;
    };
    window.addEventListener('pointerup', handleGlobalUp);
    window.addEventListener('pointercancel', handleGlobalUp);
    window.addEventListener('blur', handleGlobalUp);
    return () => {
      window.removeEventListener('pointerup', handleGlobalUp);
      window.removeEventListener('pointercancel', handleGlobalUp);
      window.removeEventListener('blur', handleGlobalUp);
    };
  }, [offsetY, isEditing]);

  return (
    <div
      ref={wrapRef}
      className="px-6 py-6 max-w-2xl mx-auto min-h-[50vh]"
      style={{ transform: `translateY(${offsetY}px)`, transition: animating ? 'transform 180ms ease-out' : 'none', touchAction: 'pan-y', willChange: 'transform' }}
      onTouchStart={onTouchStart}
      onTouchMove={onTouchMove}
      onTouchEnd={onTouchEnd}
      onWheel={onWheel}
      onPointerDown={(e) => {
        if (isEditing) return;
        if (e.pointerType !== 'touch') return;
        startYRef.current = e.clientY;
        scrollElRef.current = findScrollParent(wrapRef.current);
        setAnimating(false);
      }}
      onPointerMove={(e) => {
        if (isEditing) return;
        if (e.pointerType !== 'touch') return;
        if (!scrollElRef.current || startYRef.current == null) return;
        const scrollEl = scrollElRef.current;
        const atTop = scrollEl.scrollTop <= 0;
        const atBottom = scrollEl.scrollTop + scrollEl.clientHeight >= scrollEl.scrollHeight - 1;
        const dy = e.clientY - startYRef.current;
        if ((atTop && dy > 0) || (atBottom && dy < 0)) {
          const damped = Math.max(-60, Math.min(60, dy * 0.35));
          setOffsetY(damped);
          e.preventDefault();
        } else {
          setOffsetY(0);
        }
      }}
      onPointerUp={() => {
        if (isEditing) return;
        if (offsetY !== 0) {
          setAnimating(true);
          setOffsetY(0);
          setTimeout(() => setAnimating(false), 180);
        }
        startYRef.current = null;
        scrollElRef.current = null;
      }}
    >
      {children}
    </div>
  );
};
