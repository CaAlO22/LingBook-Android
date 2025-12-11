import React, { useState } from 'react';
import { Plus, Trash2, BookOpen, ChevronLeft, Edit2 } from 'lucide-react';
import { useStore } from '../store/useStore';
import ConfirmDialog from './ConfirmDialog';
import InputDialog from './InputDialog';

const Sidebar: React.FC = () => {
  const { subjects, currentSubjectId, addSubject, deleteSubject, renameSubject, setCurrentSubject, isSidebarOpen, toggleSidebar } = useStore();
  const [newTitle, setNewTitle] = useState('');
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);
  const [renameId, setRenameId] = useState<string | null>(null);
  const [renameDefault, setRenameDefault] = useState<string>('');

  const handleCreate = (e: React.FormEvent) => {
    e.preventDefault();
    if (newTitle.trim()) {
      addSubject(newTitle);
      setNewTitle('');
    }
  };

  return (
    <>
      {/* Mobile Overlay */}
      {isSidebarOpen && (
        <div 
          className="fixed inset-0 bg-black/20 backdrop-blur-sm z-40 lg:hidden"
          onClick={toggleSidebar}
        />
      )}

      {/* Sidebar Content */}
      <div className={`fixed lg:static inset-y-0 left-0 w-64 bg-stone-100 border-r border-stone-200 transform transition-transform duration-300 ease-in-out z-50 ${isSidebarOpen ? 'translate-x-0' : '-translate-x-full lg:translate-x-0'}`}>
        <div className="flex flex-col h-full p-4">
          <div className="flex items-center justify-between mb-8 mt-2">
             <h1 className="text-xl font-serif font-bold text-stone-800 tracking-tight">灵记 <span className="text-stone-400 font-sans font-normal text-sm">v1.0</span></h1>
             <button onClick={toggleSidebar} className="lg:hidden p-1">
               <ChevronLeft size={20} />
             </button>
          </div>

          <form onSubmit={handleCreate} className="mb-6 relative">
            <input
              type="text"
              value={newTitle}
              onChange={(e) => setNewTitle(e.target.value)}
              placeholder="新主题..."
              className="w-full pl-3 pr-10 py-2 bg-white border border-stone-200 rounded-lg text-sm focus:outline-none focus:ring-2 focus:ring-stone-300"
            />
            <button 
              type="submit"
              disabled={!newTitle.trim()}
              className="absolute right-1 top-1 p-1.5 bg-stone-200 rounded-md text-stone-600 hover:bg-stone-300 disabled:opacity-50"
            >
              <Plus size={14} />
            </button>
          </form>

          <div className="flex-1 overflow-y-auto no-scrollbar space-y-1">
            {subjects.length === 0 && (
              <p className="text-xs text-stone-400 text-center mt-10">暂无主题。</p>
            )}
            
            {subjects.map(subject => (
              <div 
                key={subject.id}
                className={`group flex items-center justify-between p-2 rounded-lg cursor-pointer transition-colors ${
                  subject.id === currentSubjectId 
                    ? 'bg-white shadow-sm text-stone-900 font-medium' 
                    : 'text-stone-500 hover:bg-stone-200/50'
                }`}
                onClick={() => setCurrentSubject(subject.id)}
              >
                <div className="flex items-center gap-2 truncate">
                  <BookOpen size={14} className={subject.id === currentSubjectId ? 'text-stone-800' : 'text-stone-400'}/>
                  <span className="truncate text-sm">{subject.title}</span>
                </div>
                <button
                  onClick={(e) => { 
                    e.stopPropagation(); 
                    setConfirmDeleteId(subject.id);
                  }}
                  className="opacity-100 p-1 hover:text-red-500 transition-opacity"
                >
                  <Trash2 size={12} />
                </button>
                <button
                  onClick={(e) => {
                    e.stopPropagation();
                    setRenameId(subject.id);
                    setRenameDefault(subject.title);
                  }}
                  className="opacity-100 p-1 hover:text-stone-800 transition-opacity"
                >
                  <Edit2 size={12} />
                </button>
              </div>
            ))}
          </div>
          
          <div className="mt-auto pt-4 border-t border-stone-200">
            <p className="text-[10px] text-stone-400 text-center">本地存储 • 无后端</p>
          </div>
        </div>
      </div>
      <ConfirmDialog
        isOpen={!!confirmDeleteId}
        title="删除主题"
        message="确定要删除这个主题吗？此操作不可恢复。"
        description="删除后不可恢复，请谨慎操作"
        danger
        confirmText="删除"
        cancelText="取消"
        onConfirm={() => {
          if (confirmDeleteId) deleteSubject(confirmDeleteId);
          setConfirmDeleteId(null);
        }}
        onCancel={() => setConfirmDeleteId(null)}
      />
      <InputDialog
        isOpen={!!renameId}
        title="重命名学科"
        label="新名称"
        defaultValue={renameDefault}
        placeholder="请输入新的学科名称"
        confirmText="保存"
        cancelText="取消"
        onConfirm={(val) => { if (renameId && val) renameSubject(renameId, val); setRenameId(null); }}
        onCancel={() => setRenameId(null)}
      />
    </>
  );
};

export default Sidebar;
