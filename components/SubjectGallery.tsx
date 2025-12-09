import React, { useState, useRef } from 'react';
import { Plus, BookOpen, Trash2, Clock, FileText, Upload } from 'lucide-react';
import { useStore } from '../store/useStore';
import { motion } from 'framer-motion';

const SubjectGallery: React.FC = () => {
  const { subjects, addSubject, setCurrentSubject, deleteSubject, importSubject } = useStore();
  const [isCreating, setIsCreating] = useState(false);
  const [newTitle, setNewTitle] = useState('');
  const fileInputRef = useRef<HTMLInputElement>(null);

  const handleCreate = (e: React.FormEvent) => {
    e.preventDefault();
    if (newTitle.trim()) {
      addSubject(newTitle);
      setNewTitle('');
      setIsCreating(false);
    }
  };

  const cancelCreate = () => {
    setIsCreating(false);
    setNewTitle('');
  };

  // Prevent click propagation for delete button
  const handleDelete = (e: React.MouseEvent, id: string) => {
    e.stopPropagation();
    if (window.confirm('确定要删除这个主题吗？此操作不可恢复。')) {
      deleteSubject(id);
    }
  };

  const handleImportClick = () => {
    fileInputRef.current?.click();
  };

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;

    const reader = new FileReader();
    reader.onload = (event) => {
      try {
        const content = event.target?.result as string;
        const data = JSON.parse(content);
        
        // Simple validation
        if (!data.title || !Array.isArray(data.fragments)) {
           throw new Error("无效的 .ling 文件格式");
        }

        importSubject(data);
        // Reset input
        if (fileInputRef.current) fileInputRef.current.value = '';
      } catch (err) {
        alert("导入失败: " + (err instanceof Error ? err.message : String(err)));
      }
    };
    reader.readAsText(file);
  };

  return (
    <div className="min-h-screen bg-paper p-6 md:p-8 overflow-y-auto">
      <div className="max-w-6xl mx-auto">
        <header className="mb-8 mt-4 md:mt-6">
          <div className="flex flex-col md:flex-row md:items-end gap-2 md:gap-4 mb-3">
            <h1 className="text-3xl md:text-4xl font-serif font-bold text-stone-800 tracking-tight leading-none">灵记 Lingji</h1>
            <div className="flex flex-wrap gap-x-2 gap-y-1 text-[10px] md:text-xs text-stone-400 font-serif italic pb-0.5 md:pb-1 opacity-80 leading-tight">
              <span>积土成山，风雨兴焉。积水成渊，蛟龙生焉。</span>
              <span className="hidden sm:inline opacity-50">|</span>
              <span>积善成德，而神明自得，圣心备焉。</span>
            </div>
          </div>
          
          <div className="flex justify-start">
            <input 
              type="file" 
              accept=".ling" 
              ref={fileInputRef} 
              className="hidden" 
              onChange={handleFileChange}
            />
            <button 
              onClick={handleImportClick}
              className="group flex items-center gap-2 px-0 py-1.5 text-stone-400 hover:text-stone-600 transition-colors text-xs"
            >
              <div className="flex items-center justify-center w-6 h-6 rounded-full bg-stone-100 group-hover:bg-stone-200 transition-colors">
                <Upload size={12} />
              </div>
              <span>导入笔记</span>
            </button>
          </div>
        </header>

        <div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-4 gap-4 md:gap-6">
          {/* Create New Card */}
          <motion.div 
            layout
            onClick={() => !isCreating && setIsCreating(true)}
            className={`relative group h-40 md:h-48 rounded-2xl border-2 border-dashed border-stone-300 flex flex-col items-center justify-center cursor-pointer hover:border-stone-400 hover:bg-white/50 transition-all ${isCreating ? 'bg-white border-stone-400 ring-2 ring-stone-200 ring-offset-2' : ''}`}
          >
            {isCreating ? (
              <form onSubmit={handleCreate} className="w-full px-6" onClick={e => e.stopPropagation()}>
                <input
                  autoFocus
                  type="text"
                  value={newTitle}
                  onChange={(e) => setNewTitle(e.target.value)}
                  onBlur={() => !newTitle.trim() && setIsCreating(false)}
                  onKeyDown={(e) => e.key === 'Escape' && cancelCreate()}
                  placeholder="输入主题名称..."
                  className="w-full text-center bg-transparent border-b border-stone-300 focus:border-stone-800 outline-none pb-2 text-stone-800 placeholder-stone-400"
                />
                <div className="mt-4 flex justify-center gap-2 text-xs text-stone-400">
                  <span>按回车确认</span>
                </div>
              </form>
            ) : (
              <div className="flex flex-col items-center gap-2 text-stone-400 group-hover:text-stone-600">
                <Plus size={28} />
                <span className="font-medium text-sm md:text-base">新建学科</span>
              </div>
            )}
          </motion.div>

          {/* Subject Cards */}
          {subjects.map((subject) => (
            <motion.div
              layout
              key={subject.id}
              onClick={() => setCurrentSubject(subject.id)}
              className="group relative h-40 md:h-48 bg-white rounded-2xl p-5 md:p-6 shadow-sm border border-stone-100 hover:shadow-md hover:border-stone-200 transition-all cursor-pointer flex flex-col justify-between"
            >
              <div>
                <h3 className="font-serif font-bold text-lg md:text-xl text-stone-800 line-clamp-2 mb-2 group-hover:text-stone-600 transition-colors">
                  {subject.title}
                </h3>
                <div className="flex items-center gap-2 text-xs text-stone-400">
                  <Clock size={12} />
                  <span>{new Date(subject.createdAt).toLocaleDateString()}</span>
                </div>
              </div>

              <div className="flex justify-between items-end">
                <div className="flex gap-3 text-stone-400">
                   <div className="flex items-center gap-1" title="碎片">
                     <FileText size={14} />
                     <span className="text-xs">{subject.fragments.length}</span>
                   </div>
                   <div className="flex items-center gap-1" title="笔记字数">
                     <BookOpen size={14} />
                     <span className="text-xs">{subject.aggregatedNote.length}</span>
                   </div>
                </div>
                
                <button
                  onClick={(e) => handleDelete(e, subject.id)}
                  className="p-2 -mr-2 -mb-2 text-stone-300 hover:text-red-500 hover:bg-red-50 rounded-full transition-all opacity-0 group-hover:opacity-100 md:opacity-0 focus:opacity-100"
                >
                  <Trash2 size={16} />
                </button>
              </div>
            </motion.div>
          ))}
        </div>
      </div>
    </div>
  );
};

export default SubjectGallery;