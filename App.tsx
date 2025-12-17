import React, { useState, useEffect } from 'react';
import { Settings as SettingsIcon } from 'lucide-react';
import { useStore } from './store/useStore';
import SubjectGallery from './components/SubjectGallery';
import SettingsModal from './components/SettingsModal';
import SettingsPage from './components/SettingsPage';
import SubjectDetail from './components/SubjectDetail';

const App: React.FC = () => {
  const [isSettingsOpen, setIsSettingsOpen] = useState(false);
  
  const { 
    currentSubjectId, 
    setCurrentSubject,
    subjects, 
    settings
  } = useStore();

  const currentSubject = subjects.find(s => s.id === currentSubjectId);

  useEffect(() => {
    const ready = [settings.apiKey, settings.baseUrl, settings.modelName]
      .every((v) => typeof v === 'string' && v.trim().length > 0);
    setIsSettingsOpen(!ready);
  }, [settings.apiKey, settings.baseUrl, settings.modelName]);

  useEffect(() => {
    const win: any = window as any;
    const plus = win.plus;
    if (plus && plus.key) {
      const handler = () => { try { plus.runtime.quit(); } catch {} };
      plus.key.addEventListener('backbutton', handler);
      return () => { try { plus.key.removeEventListener('backbutton', handler); } catch {} };
    }
    const ua = navigator.userAgent || '';
    const isStandalone = (window.matchMedia && window.matchMedia('(display-mode: standalone)').matches) || (navigator as any).standalone === true;
    const isAndroidWV = /Android/i.test(ua) && /wv/i.test(ua);
    if (isStandalone || isAndroidWV) {
      const onPop = (e: PopStateEvent) => {
        e.preventDefault();
        if (win.plus && win.plus.runtime) { try { win.plus.runtime.quit(); } catch {} }
        else { try { window.close(); } catch {} }
      };
      try { history.pushState(null, document.title, location.href); } catch {}
      window.addEventListener('popstate', onPop);
      return () => { window.removeEventListener('popstate', onPop); };
    }
  }, []);

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-paper text-ink font-sans">
      {/* 当需要强制配置时，仍可弹出一次性模态以提醒用户 */}
      {/* 但常规交互改为一级目录页面 */}
      {false && <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} />}

      {/* Router Logic: Gallery vs Detail */}
      {isSettingsOpen ? (
        <SettingsPage onBack={() => setIsSettingsOpen(false)} />
      ) : !currentSubjectId || !currentSubject ? (
        <>
          <SubjectGallery />
          {/* Global FAB for Settings in Gallery Mode */}
          <div className="fixed bottom-6 right-6 z-50">
             <button 
               onClick={() => setIsSettingsOpen(true)} 
               className="p-3 bg-white shadow-lg border border-stone-100 rounded-full text-stone-500 hover:text-stone-800 transition-colors"
             >
               <SettingsIcon size={24} />
             </button>
          </div>
        </>
      ) : (
        <SubjectDetail 
          subject={currentSubject}
          onBack={() => setCurrentSubject(null)}
          onOpenSettings={() => setIsSettingsOpen(true)}
        />
      )}
    </div>
  );
};

export default App;
