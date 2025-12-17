import React, { useState, useRef, useEffect } from 'react';
import { Plus, BookOpen, Trash2, Clock, FileText, Upload, Edit2, ClipboardPaste } from 'lucide-react';
import { useStore } from '../store/useStore';
import { motion } from 'framer-motion';
import ConfirmDialog from './ConfirmDialog';
import InputDialog from './InputDialog';
import { pickFileTextViaPlus } from '../services/nativeFile';
import { decodeLing82 } from '../services/codec82';

const SubjectGallery: React.FC = () => {
  const { subjects, addSubject, setCurrentSubject, deleteSubject, renameSubject, importSubject } = useStore();
  const [isCreating, setIsCreating] = useState(false);
  const [newTitle, setNewTitle] = useState('');
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);
  const [renameId, setRenameId] = useState<string | null>(null);
  const [renameDefault, setRenameDefault] = useState<string>('');
  const [now, setNow] = useState(new Date());
  const [clipboardInputOpen, setClipboardInputOpen] = useState(false);
  const [clipboardInputValue, setClipboardInputValue] = useState('');
  useEffect(() => {
    const id = setInterval(() => setNow(new Date()), 1000);
    return () => clearInterval(id);
  }, []);

  const processFile = (file: File) => {
    const reader = new FileReader();
    reader.onload = (event) => {
      try {
        const content = event.target?.result as string;
        const data = JSON.parse(content);
        if (!data.title || !Array.isArray(data.fragments)) {
          throw new Error('无效的 .ling 文件格式');
        }
        importSubject(data);
      } catch (err) {
        alert('导入失败: ' + (err instanceof Error ? err.message : String(err)));
      }
    };
    reader.readAsText(file);
  };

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

  const handleDelete = (e: React.MouseEvent, id: string) => {
    e.stopPropagation();
    setConfirmDeleteId(id);
  };

  const handleImportClick = async () => {
    // Prefer the modern file picker on mobile to avoid photo-only picker
    const anyWindow = window as any;
    // HBuilderX (HTML5+) native environment
    if (anyWindow.plus) {
      try {
        const text = await pickFileTextViaPlus();
        const data = JSON.parse(text);
        if (!data.title || !Array.isArray(data.fragments)) throw new Error('无效的 .ling 文件格式');
        importSubject(data);
        return;
      } catch (e: any) {
        if (e && /not available/i.test(e.message || '')) {
          // fall through to other pickers
        } else {
          // Abort silently on user cancel; otherwise show error
          const msg = String(e?.message || e);
          if (!/Abort/i.test(msg)) alert('导入失败: ' + msg);
          return;
        }
      }
    }
    if (typeof anyWindow.showOpenFilePicker === 'function') {
      try {
        const [handle] = await anyWindow.showOpenFilePicker({
          multiple: false,
          types: [
            {
              description: 'Ling Notes',
              accept: {
                'application/json': ['.ling', '.json'],
                'text/plain': ['.ling', '.txt'],
                'application/octet-stream': ['.ling']
              }
            }
          ]
        });
        const file = await handle.getFile();
        processFile(file);
        return;
      } catch (err: any) {
        // AbortError means user cancelled; fallback only on other errors
        if (err && err.name === 'AbortError') return;
      }
    }
    // Fallback for Android WebView which often shows camera picker unless accept is * / *
    const ua = navigator.userAgent || '';
    const isAndroid = /Android/i.test(ua);
    const isWebView = /wv/i.test(ua) || (!('chrome' in (window as any)) && !('showOpenFilePicker' in anyWindow));
    if (isAndroid && isWebView) {
      const temp = document.createElement('input');
      temp.type = 'file';
      temp.accept = '*/*';
      temp.onchange = (e: Event) => {
        const target = e.target as HTMLInputElement;
        const file = target.files?.[0];
        if (file) processFile(file);
      };
      temp.click();
      return;
    }
    // Default fallback to hidden input
    fileInputRef.current?.click();
  };

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    processFile(file);
    if (fileInputRef.current) fileInputRef.current.value = '';
  };
  const handleImportClipboard = async () => {
    try {
      if (!navigator.clipboard || !navigator.clipboard.readText) throw new Error('clipboard API unavailable');
      const text = await navigator.clipboard.readText();
      let data: any;
      try {
        data = await decodeLing82(text);
      } catch {
        data = JSON.parse(text);
      }
      if (!data.title || !Array.isArray(data.fragments)) throw new Error('无效的 .ling 文件格式');
      importSubject(data);
    } catch (e: any) {
      setClipboardInputValue('');
      setClipboardInputOpen(true);
    }
  };

  return (
    <>
    <div className="min-h-screen bg-paper p-6 md:p-8 overflow-y-auto">
      <div className="max-w-6xl mx-auto">
        <div className="sticky top-0 z-20 bg-paper/50 backdrop-blur flex justify-end px-2 py-1">
          <span className="text-xs text-stone-500 font-mono" title="当前时间">{now.toLocaleString()}</span>
        </div>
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
              accept=".ling,application/json,text/plain,application/octet-stream" 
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
            <button 
              onClick={handleImportClipboard}
              className="group flex items-center gap-2 px-2 py-1.5 text-stone-400 hover:text-stone-600 transition-colors text-xs"
              title="从剪贴板导入 .ling"
            >
              <div className="flex items-center justify-center w-6 h-6 rounded-full bg-stone-100 group-hover:bg-stone-200 transition-colors">
                <ClipboardPaste size={12} />
              </div>
              <span>剪贴板导入</span>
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

              <div className="flex justify-between items-center">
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
                <div className="flex items-center gap-1">
                  <button
                    onClick={(e) => handleDelete(e, subject.id)}
                    className="p-2 text-stone-300 hover:text-red-500 hover:bg-red-50 rounded-full transition-all opacity-100"
                  >
                    <Trash2 size={16} />
                  </button>
                  <button
                    onClick={(e) => { e.stopPropagation(); setRenameId(subject.id); setRenameDefault(subject.title); }}
                    className="p-2 text-stone-300 hover:text-stone-700 hover:bg-stone-50 rounded-full transition-all opacity-100"
                  >
                    <Edit2 size={16} />
                  </button>
                </div>
              </div>
            </motion.div>
          ))}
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
    <InputDialog
      isOpen={clipboardInputOpen}
      title="剪贴板导入"
      label="粘贴 .ling 原文或 LING82 编码"
      defaultValue={clipboardInputValue}
      placeholder="粘贴内容后点击“导入”"
      confirmText="导入"
      cancelText="取消"
      multiline
      onConfirm={async (val) => {
        try {
          const data = await decodeLing82(val);
          if (!data.title || !Array.isArray(data.fragments)) throw new Error('无效的 .ling 文件格式');
          importSubject(data);
          setClipboardInputOpen(false);
          setClipboardInputValue('');
        } catch (err: any) {
          try {
            const data = JSON.parse(val);
            if (!data.title || !Array.isArray(data.fragments)) throw new Error('无效的 .ling 文件格式');
            importSubject(data);
            setClipboardInputOpen(false);
            setClipboardInputValue('');
          } catch (e2: any) {
            alert('导入失败: ' + (e2?.message || String(e2)));
          }
        }
      }}
      onCancel={() => { setClipboardInputOpen(false); setClipboardInputValue(''); }}
    />
    </>
  );
};

export default SubjectGallery;
