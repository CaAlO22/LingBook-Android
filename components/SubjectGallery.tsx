import React, { useState } from 'react';
import { Plus, BookOpen, Trash2, Clock, FileText } from 'lucide-react';
import { useStore } from '../store/useStore';
import { motion } from 'framer-motion';

const SubjectGallery: React.FC = () => {
  const { subjects, addSubject, setCurrentSubject, deleteSubject } = useStore();
  const [isCreating, setIsCreating] = useState(false);
  const [newTitle, setNewTitle] = useState('');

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

  return (
    <div className="min-h-screen bg-paper p-8 overflow-y-auto">
      <div className="max-w-6xl mx-auto">
        <header className="mb-12 mt-4">
          <h1 className="text-4xl font-serif font-bold text-stone-800 mb-2">灵记 Lingji</h1>
          <p className="text-stone-500">所有的知识，始于碎片，终于结构。</p>
        </header>

        <div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-4 gap-6">
          {/* Create New Card */}
          <motion.div 
            layout
            onClick={() => !isCreating && setIsCreating(true)}
            className={`relative group h-48 rounded-2xl border-2 border-dashed border-stone-300 flex flex-col items-center justify-center cursor-pointer hover:border-stone-400 hover:bg-white/50 transition-all ${isCreating ? 'bg-white border-stone-400 ring-2 ring-stone-200 ring-offset-2' : ''}`}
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
                <Plus size={32} />
                <span className="font-medium">新建学科</span>
              </div>
            )}
          </motion.div>

          {/* Subject Cards */}
          {subjects.map((subject) => (
            <motion.div
              layout
              key={subject.id}
              onClick={() => setCurrentSubject(subject.id)}
              className="group relative h-48 bg-white rounded-2xl p-6 shadow-sm border border-stone-100 hover:shadow-md hover:-translate-y-1 transition-all cursor-pointer flex flex-col justify-between"
            >
              <div>
                <div className="flex justify-between items-start mb-2">
                  <div className="p-2 bg-stone-100 rounded-lg text-stone-600">
                    <BookOpen size={20} />
                  </div>
                  <button
                    onClick={(e) => handleDelete(e, subject.id)}
                    className="p-1.5 text-stone-300 hover:text-red-500 hover:bg-red-50 rounded-full transition-colors opacity-0 group-hover:opacity-100"
                  >
                    <Trash2 size={16} />
                  </button>
                </div>
                <h3 className="text-lg font-bold text-stone-800 line-clamp-2 leading-tight">
                  {subject.title}
                </h3>
              </div>

              <div className="space-y-2">
                <div className="flex items-center text-xs text-stone-400 gap-1.5">
                  <FileText size={12} />
                  <span>{subject.fragments.length} 个碎片</span>
                </div>
                <div className="flex items-center text-xs text-stone-400 gap-1.5">
                  <Clock size={12} />
                  <span>{new Date(subject.createdAt).toLocaleDateString()}</span>
                </div>
              </div>
            </motion.div>
          ))}
        </div>
      </div>
    </div>
  );
};

export default SubjectGallery;