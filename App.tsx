import React, { useState, useEffect } from 'react';
import { motion, AnimatePresence } from 'framer-motion';
import { ChevronLeft, Search, Settings as SettingsIcon, Sparkles, BookOpen } from 'lucide-react';
import { useStore } from './store/useStore';
import SubjectGallery from './components/SubjectGallery';
import SettingsModal from './components/SettingsModal';
import InputCapsule from './components/InputCapsule';
import FragmentView from './components/FragmentView';
import NoteView from './components/NoteView';

const App: React.FC = () => {
  const [activeTab, setActiveTab] = useState<'stream' | 'note'>('stream');
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  
  const { 
    currentSubjectId, 
    setCurrentSubject,
    subjects, 
    settings
  } = useStore();

  const currentSubject = subjects.find(s => s.id === currentSubjectId);

  // Auto-open settings if api key is missing AND we are using OpenAI
  useEffect(() => {
    if (settings.provider === 'openai' && !settings.apiKey) {
      setIsSettingsOpen(true);
    }
  }, [settings.apiKey, settings.provider]);

  const handleBack = () => {
    setCurrentSubject(null);
  };

  // 1. Render Gallery if no subject selected
  if (!currentSubjectId || !currentSubject) {
    return (
      <>
        <SubjectGallery />
        <div className="fixed bottom-6 right-6 z-50">
           <button 
             onClick={() => setIsSettingsOpen(true)} 
             className="p-3 bg-white shadow-lg border border-stone-100 rounded-full text-stone-500 hover:text-stone-800 transition-colors"
           >
             <SettingsIcon size={24} />
           </button>
        </div>
        <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} />
      </>
    );
  }

  // 2. Framer Motion Variants for Tab Switching
  const variants = {
    enter: (direction: number) => ({
      x: direction > 0 ? 300 : -300,
      opacity: 0
    }),
    center: {
      zIndex: 1,
      x: 0,
      opacity: 1
    },
    exit: (direction: number) => ({
      zIndex: 0,
      x: direction < 0 ? 300 : -300,
      opacity: 0
    })
  };

  const swipeConfidenceThreshold = 10000;
  const swipePower = (offset: number, velocity: number) => {
    return Math.abs(offset) * velocity;
  };

  const paginate = (newDirection: number) => {
    if (newDirection === 1 && activeTab === 'stream') setActiveTab('note');
    if (newDirection === -1 && activeTab === 'note') setActiveTab('stream');
  };

  const direction = activeTab === 'note' ? 1 : -1;

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-paper text-ink font-sans">
      <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} />

      {/* Main Content (Subject View) */}
      <div className="flex-1 flex flex-col h-full relative overflow-hidden">
        
        {/* Top Header */}
        <header className="h-14 flex items-center justify-between px-4 border-b border-stone-100 bg-paper/50 backdrop-blur z-20">
          <div className="flex items-center gap-3">
            <button 
              onClick={handleBack} 
              className="flex items-center gap-1 pr-3 pl-1 py-1.5 hover:bg-stone-100 rounded-lg text-stone-600 transition-colors"
              title="返回学科列表"
            >
              <ChevronLeft size={22} />
              <span className="text-sm font-medium">返回</span>
            </button>
            <h2 className="font-serif font-bold text-lg text-stone-800 truncate max-w-[150px] sm:max-w-md">
              {currentSubject.title}
            </h2>
          </div>

          <div className="flex items-center gap-2">
            <div className="relative hidden sm:block">
               <Search size={16} className="absolute left-2 top-2 text-stone-400" />
               <input 
                 type="text" 
                 placeholder="搜索笔记..." 
                 value={searchQuery}
                 onChange={(e) => setSearchQuery(e.target.value)}
                 className="pl-8 pr-4 py-1.5 bg-stone-100 rounded-full text-sm focus:outline-none focus:ring-1 focus:ring-stone-300 w-32 transition-all focus:w-48"
               />
            </div>
            <button onClick={() => setIsSettingsOpen(true)} className="p-2 hover:bg-stone-100 rounded-full text-stone-500">
              <SettingsIcon size={20} />
            </button>
          </div>
        </header>

        {/* Tab Switcher */}
        <div className="flex justify-center py-2 bg-paper/50 backdrop-blur z-20 border-b border-stone-50">
          <div className="flex bg-stone-100/50 p-1 rounded-full">
            <button
              onClick={() => setActiveTab('stream')}
              className={`px-4 py-1.5 rounded-full text-sm font-medium transition-all ${
                activeTab === 'stream' 
                  ? 'bg-white text-stone-800 shadow-sm' 
                  : 'text-stone-500 hover:text-stone-700'
              }`}
            >
              <div className="flex items-center gap-2">
                <Sparkles size={14} />
                <span>碎片流</span>
              </div>
            </button>
            <button
              onClick={() => setActiveTab('note')}
              className={`px-4 py-1.5 rounded-full text-sm font-medium transition-all ${
                activeTab === 'note' 
                  ? 'bg-white text-stone-800 shadow-sm' 
                  : 'text-stone-500 hover:text-stone-700'
              }`}
            >
              <div className="flex items-center gap-2">
                <BookOpen size={14} />
                <span>结构化笔记</span>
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
              drag="x"
              dragConstraints={{ left: 0, right: 0 }}
              dragElastic={1}
              onDragEnd={(e, { offset, velocity }) => {
                const swipe = swipePower(offset.x, velocity.x);
                if (swipe < -swipeConfidenceThreshold) {
                  paginate(1);
                } else if (swipe > swipeConfidenceThreshold) {
                  paginate(-1);
                }
              }}
            >
              {activeTab === 'stream' ? (
                <FragmentView fragments={currentSubject.fragments} />
              ) : (
                <NoteView content={currentSubject.aggregatedNote} />
              )}
            </motion.div>
          </AnimatePresence>
        </div>

        {/* Input Capsule - Fixed at bottom */}
        <InputCapsule activeTab={activeTab} currentSubject={currentSubject} />
      </div>
    </div>
  );
};

export default App;