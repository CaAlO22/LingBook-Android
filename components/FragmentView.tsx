import React, { useEffect, useRef, useState } from 'react';
import { motion } from 'framer-motion';
import { Fragment } from '../types';
import { Edit2, Trash2 } from 'lucide-react';
import InputDialog from './InputDialog';
import ConfirmDialog from './ConfirmDialog';
import { useStore } from '../store/useStore';
import { LLMService } from '../services/llmService';

interface Props {
  fragments: Fragment[];
  subjectId: string;
  onModalOpenChange?: (open: boolean) => void;
}

const FragmentView: React.FC<Props> = ({ fragments, subjectId, onModalOpenChange }) => {
  const bottomRef = useRef<HTMLDivElement>(null);
  const wrapRef = useRef<HTMLDivElement>(null);
  const startYRef = useRef<number | null>(null);
  const scrollElRef = useRef<HTMLElement | null>(null);
  const [offsetY, setOffsetY] = useState(0);
  const [animating, setAnimating] = useState(false);
  const wheelAnimatingRef = useRef(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingDefault, setEditingDefault] = useState<string>('');
  const [deleteId, setDeleteId] = useState<string | null>(null);
  const [suggestOpen, setSuggestOpen] = useState(false);
  const { updateFragment, deleteFragment, updateAggregatedNote, setIsProcessing, settings } = useStore();

  useEffect(() => {
    const ae = document.activeElement as HTMLElement | null;
    const isInputFocused = !!ae && (
      ae.tagName === 'INPUT' ||
      ae.tagName === 'TEXTAREA' ||
      ae.getAttribute('contenteditable') === 'true'
    );
    const processing = useStore.getState().isProcessing;
    if (processing || isInputFocused) return;
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [fragments]);

  useEffect(() => {
    const handleGlobalUp = () => {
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
  }, [offsetY]);

  if (fragments.length === 0) {
    return (
      <div className="h-full flex flex-col items-center justify-center text-stone-300 p-8">
        <div className="mb-4 text-4xl opacity-20">💭</div>
        <p>暂无片段。</p>
        <p className="text-sm mt-2">在下方输入以添加知识。</p>
      </div>
    );
  }

  const findScrollParent = (el: HTMLElement | null): HTMLElement | null => {
    let node: HTMLElement | null = el?.parentElement;
    while (node) {
      const style = getComputedStyle(node);
      const canScroll = /(auto|scroll|overlay)/.test(style.overflowY) || node.scrollHeight > node.clientHeight;
      if (canScroll) return node;
      node = node.parentElement;
    }
    // fallback to document scrolling element
    const docEl = document.scrollingElement as HTMLElement | null;
    return docEl;
  };

  const onTouchStart = (e: React.TouchEvent<HTMLDivElement>) => {
    startYRef.current = e.touches[0].clientY;
    scrollElRef.current = findScrollParent(wrapRef.current);
    setAnimating(false);
  };

  const onTouchMove = (e: React.TouchEvent<HTMLDivElement>) => {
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
    if (offsetY !== 0) {
      setAnimating(true);
      setOffsetY(0);
      setTimeout(() => setAnimating(false), 180);
    }
    startYRef.current = null;
    scrollElRef.current = null;
  };

  const onWheel = (e: React.WheelEvent<HTMLDivElement>) => {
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
      // allow the offset to apply, then animate back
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

  return (
    <div
      ref={wrapRef}
      className="px-4 py-6 space-y-4 pb-48"
      style={{ transform: `translateY(${offsetY}px)`, transition: animating ? 'transform 180ms ease-out' : 'none', touchAction: 'pan-y', willChange: 'transform' }}
      onTouchStart={onTouchStart}
      onTouchMove={onTouchMove}
      onTouchEnd={onTouchEnd}
      onWheel={onWheel}
      onPointerDown={(e) => {
        if (e.pointerType !== 'touch') return;
        startYRef.current = e.clientY;
        scrollElRef.current = findScrollParent(wrapRef.current);
        setAnimating(false);
      }}
      onPointerMove={(e) => {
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
        if (offsetY !== 0) {
          setAnimating(true);
          setOffsetY(0);
          setTimeout(() => setAnimating(false), 180);
        }
        startYRef.current = null;
        scrollElRef.current = null;
      }}
    >
      {fragments.map((f, idx) => {
        const isRecent = Date.now() - f.timestamp < 1000 * 60 * 5;
        const bubbleClass = isRecent
          ? "bg-white border border-stone-200 ring-1 ring-stone-100"
          : "bg-stone-50 border border-stone-200";
        return (
          <motion.div
            key={f.id}
            initial={{ opacity: 0, y: 8 }}
            animate={{ opacity: 1, y: 0 }}
            transition={{ duration: 0.18, ease: 'easeOut' }}
            className="flex justify-end"
          >
            <div
              className={`${bubbleClass} rounded-2xl rounded-tr-sm px-4 py-3 max-w-[85%] shadow-sm hover:shadow-md transition-shadow border-r-4 border-r-stone-200`
              }
            >
              <div className="text-[10px] text-stone-400 mb-1">#{idx + 1}</div>
              <p className="text-stone-800 text-sm whitespace-pre-wrap leading-relaxed">{f.content}</p>
              <div className="mt-2 flex items-center justify-end gap-1">
                {isRecent && (
                  <span className="mr-2 text-[10px] px-1.5 py-0.5 rounded-full bg-stone-100 text-stone-500">新</span>
                )}
                <button
                  className="p-1 rounded hover:bg-stone-100 text-stone-500"
                  title="编辑片段"
                  onClick={() => { setEditingId(f.id); setEditingDefault(f.content); onModalOpenChange?.(true); }}
                >
                  <Edit2 size={14} />
                </button>
                <button
                  className="p-1 rounded hover:bg-stone-100 text-stone-500"
                  title="删除片段"
                  onClick={() => setDeleteId(f.id)}
                >
                  <Trash2 size={14} />
                </button>
                <span className="text-[10px] text-stone-400">
                  {new Date(f.timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                </span>
              </div>
            </div>
          </motion.div>
        );
      })}
      <div ref={bottomRef} />
      <InputDialog
        isOpen={!!editingId}
        title="编辑片段"
        label="内容"
        defaultValue={editingDefault}
        placeholder="修改片段内容"
        confirmText="保存"
        multiline
        onConfirm={(value) => { if (!editingId) return; updateFragment(subjectId, editingId, value); setEditingId(null); setSuggestOpen(true); onModalOpenChange?.(false); }}
        onCancel={() => { setEditingId(null); onModalOpenChange?.(false); }}
      />

      <ConfirmDialog
        isOpen={!!deleteId}
        title="删除片段"
        message="确定要删除该知识碎片？"
        danger
        confirmText="删除"
        onConfirm={() => { if (!deleteId) return; deleteFragment(subjectId, deleteId); setDeleteId(null); setSuggestOpen(true); }}
        onCancel={() => setDeleteId(null)}
      />

      <ConfirmDialog
        isOpen={suggestOpen}
        title="建议重写笔记"
        message="片段已编辑或删除，是否重写 AI 笔记以同步变化？"
        confirmText="重写笔记"
        cancelText="稍后"
        onConfirm={async () => {
          setSuggestOpen(false);
          if (useStore.getState().isProcessing) { return; }
          try {
            setIsProcessing(true, "正在基于全量碎片编织笔记");
            const s = useStore.getState().subjects.find(x => x.id === subjectId);
            if (!s) { setIsProcessing(false); return; }
            let acc = '';
            const refined = await LLMService.streamRefineNote(
              s.fragments,
              s.aggregatedNote,
              settings,
              (t) => { acc += t; useStore.getState().setProcessingStream(acc); }
            );
            updateAggregatedNote(refined);
          } catch (e) {
            alert("重写失败");
          } finally {
            setIsProcessing(false);
          }
        }}
        onCancel={() => setSuggestOpen(false)}
      />
    </div>
  );
};

export default FragmentView;
