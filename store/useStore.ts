import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import { AppState, Subject, Fragment } from '../types';
import { v4 as uuidv4 } from 'uuid'; 
import * as db from '../services/db';

const generateId = () => Math.random().toString(36).substring(2, 9);

// 生成 5 到 10 之间的随机数
const generateRandomMergeThreshold = () => Math.floor(Math.random() * 6) + 5;

// Custom storage adapter that uses IndexedDB but falls back to localStorage for migration
const idbStorage = {
  getItem: async (name: string): Promise<string | null> => {
    // 1. Try to get data from IndexedDB
    const value = await db.getItem(name);
    if (value) {
      return value;
    }
    
    // 2. Migration: If not in IDB, check localStorage
    const localValue = localStorage.getItem(name);
    if (localValue) {
      // If found in localStorage, migrate it to IDB immediately
      await db.setItem(name, localValue);
      // We don't delete from localStorage immediately to be safe, 
      // but the next write will go to IDB.
      return localValue;
    }
    
    return null;
  },
  setItem: async (name: string, value: string): Promise<void> => {
    await db.setItem(name, value);
  },
  removeItem: async (name: string): Promise<void> => {
    await db.removeItem(name);
    localStorage.removeItem(name); // Clean up both
  },
};

export const useStore = create<AppState>()(
  persist(
    (set, get) => ({
      settings: {
        provider: 'openai',
        baseUrl: '',
        apiKey: '',
        modelName: 'gpt-4o',
      },
      setSettings: (settings) => set({ settings }),

      subjects: [],
      currentSubjectId: null,
      isSidebarOpen: false,
      isProcessing: false,
      processingMessage: null,
      processingStreamLine: null,

      setIsProcessing: (loading, message = null) => set({ 
        isProcessing: loading,
        processingMessage: loading ? message : null,
        processingStreamLine: loading ? '' : null
      }),

      setProcessingStream: (text) => set({ processingStreamLine: text }),

      addSubject: (title) => {
        const newSubject: Subject = {
          id: generateId(),
          title,
          fragments: [],
          unmergedFragments: [], // 初始化未聚合片段数组
          nextMergeThreshold: generateRandomMergeThreshold(), // 初始化下次聚合阈值
          aggregatedNote: `# ${title}\n\n*创建于: ${new Date().toLocaleDateString()}*\n\n欢迎来到您的新笔记本。开始在左侧添加片段以构建此笔记！`,
          prevAggregatedNote: undefined,
          studyPlan: '',
          createdAt: Date.now(),
        };
        set((state) => ({
          subjects: [newSubject, ...state.subjects],
          currentSubjectId: newSubject.id,
          isSidebarOpen: false // Auto close on mobile
        }));
      },

      importSubject: (importedSubject) => {
        set((state) => {
          // Regenerate ID to ensure uniqueness, but keep other data
          const newSubject: Subject = {
            ...importedSubject,
            id: generateId(),
            // Optionally we could append "(Imported)" to the title, but keeping it as is 
            // is usually better for backups.
          };
          
          return {
            subjects: [newSubject, ...state.subjects],
            currentSubjectId: newSubject.id,
            isSidebarOpen: false
          };
        });
      },

      deleteSubject: (id) => {
        set((state) => {
          const newSubjects = state.subjects.filter((s) => s.id !== id);
          return {
            subjects: newSubjects,
            // If the deleted subject was active, go back to the gallery (null)
            currentSubjectId: state.currentSubjectId === id 
              ? null
              : state.currentSubjectId
          };
        });
      },

      renameSubject: (id, title) => {
        set((state) => ({
          subjects: state.subjects.map((s) => s.id === id ? { ...s, title } : s)
        }));
      },

      setCurrentSubject: (id) => set({ currentSubjectId: id, isSidebarOpen: false }),
      toggleSidebar: () => set((state) => ({ isSidebarOpen: !state.isSidebarOpen })),

      addFragment: (content) => {
        const { currentSubjectId } = get();
        if (!currentSubjectId) return false;

        let shouldPerformBatchMerge = false;
        const newFragment: Fragment = { id: generateId(), content, timestamp: Date.now() };

        set((state) => ({
          subjects: state.subjects.map((s) => {
            if (s.id === currentSubjectId) {
              const updatedUnmergedFragments = [...s.unmergedFragments, newFragment];
              shouldPerformBatchMerge = updatedUnmergedFragments.length >= s.nextMergeThreshold;
              return {
                ...s,
                fragments: [...s.fragments, newFragment], // 添加到所有片段以供显示
                unmergedFragments: updatedUnmergedFragments, // 添加到未聚合片段以供批处理
              };
            }
            return s;
          })
        }));
        return shouldPerformBatchMerge; // 返回是否应该触发批处理聚合
      },

      updateAggregatedNote: (content) => {
        const { currentSubjectId } = get();
        if (!currentSubjectId) return;
        set((state) => ({
          subjects: state.subjects.map((s) => 
            s.id === currentSubjectId 
              ? { ...s, prevAggregatedNote: s.aggregatedNote, aggregatedNote: content } 
              : s
          )
        }));
      },

      rollbackAggregatedNote: () => {
        const { currentSubjectId } = get();
        if (!currentSubjectId) return;
        set((state) => ({
          subjects: state.subjects.map((s) => {
            if (s.id !== currentSubjectId) return s;
            if (!s.prevAggregatedNote) return s;
            return { ...s, aggregatedNote: s.prevAggregatedNote, prevAggregatedNote: undefined };
          })
        }));
      },

      updateStudyPlan: (content) => {
        const { currentSubjectId } = get();
        if (!currentSubjectId) return;
        set((state) => ({
          subjects: state.subjects.map((s) => 
            s.id === currentSubjectId ? { ...s, studyPlan: content } : s
          )
        }));
      },

      completeBatchMerge: (subjectId, mergedFragmentIds) => {
        set((state) => ({
          subjects: state.subjects.map((s) => {
            if (s.id === subjectId) {
              // 关键修复：只移除那些已经成功合并的片段 ID
              // 这样如果在 AI 思考期间用户添加了新片段，新片段会被保留下来
              const remainingFragments = s.unmergedFragments.filter(f => !mergedFragmentIds.includes(f.id));
              
              return { 
                ...s, 
                unmergedFragments: remainingFragments, 
                // 每次合并完成后重置阈值，保持节奏的随机性
                nextMergeThreshold: generateRandomMergeThreshold() 
              };
            }
            return s;
          })
        }));
      },

      updateFragment: (subjectId, fragmentId, content) => {
        set((state) => ({
          subjects: state.subjects.map((s) => {
            if (s.id !== subjectId) return s;
            return {
              ...s,
              fragments: s.fragments.map(f => f.id === fragmentId ? { ...f, content } : f),
              unmergedFragments: s.unmergedFragments.map(f => f.id === fragmentId ? { ...f, content } : f),
            };
          })
        }));
      },

      deleteFragment: (subjectId, fragmentId) => {
        set((state) => ({
          subjects: state.subjects.map((s) => {
            if (s.id !== subjectId) return s;
            return {
              ...s,
              fragments: s.fragments.filter(f => f.id !== fragmentId),
              unmergedFragments: s.unmergedFragments.filter(f => f.id !== fragmentId),
            };
          })
        }));
      }
    }),
    {
      name: 'lingji-storage',
      storage: createJSONStorage(() => idbStorage),
    }
  )
);
