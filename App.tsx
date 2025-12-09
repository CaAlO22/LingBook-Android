import React, { useState, useEffect } from 'react';
import { Settings as SettingsIcon } from 'lucide-react';
import { useStore } from './store/useStore';
import SubjectGallery from './components/SubjectGallery';
import SettingsModal from './components/SettingsModal';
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

  // Auto-open settings if api key is missing AND we are using OpenAI
  useEffect(() => {
    if (settings.provider === 'openai' && !settings.apiKey) {
      setIsSettingsOpen(true);
    }
  }, [settings.apiKey, settings.provider]);

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-paper text-ink font-sans">
      <SettingsModal isOpen={isSettingsOpen} onClose={() => setIsSettingsOpen(false)} />

      {/* Router Logic: Gallery vs Detail */}
      {!currentSubjectId || !currentSubject ? (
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