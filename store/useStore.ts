import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import { AppState, Subject, Fragment } from '../types';
import { v4 as uuidv4 } from 'uuid'; // Assumption: using a simple generator logic if uuid not avail, but for this generic prompt we'll use a simple random string generator

const generateId = () => Math.random().toString(36).substring(2, 9);

// 生成 5 到 10 之间的随机数
const generateRandomMergeThreshold = () => Math.floor(Math.random() * 6) + 5;

export const useStore = create<AppState>()(
  persist(
    (set, get) => ({
      settings: {
        provider: 'gemini',
        baseUrl: 'https://generativelanguage.googleapis.com/v1beta',
        apiKey: '',
        modelName: 'gemini-2.5-flash',
      },
      setSettings: (settings) => set({ settings }),

      subjects: [],
      currentSubjectId: null,
      isSidebarOpen: false,
      isProcessing: false,

      setIsProcessing: (loading) => set({ isProcessing: loading }),

      addSubject: (title) => {
        const newSubject: Subject = {
          id: generateId(),
          title,
          fragments: [],
          unmergedFragments: [], // 初始化未聚合片段数组
          nextMergeThreshold: generateRandomMergeThreshold(), // 初始化下次聚合阈值
          aggregatedNote: `# ${title}\n\n*创建于: ${new Date().toLocaleDateString()}*\n\n欢迎来到您的新笔记本。开始在左侧添加片段以构建此笔记！`,
          studyPlan: '',
          createdAt: Date.now(),
        };
        set((state) => ({
          subjects: [newSubject, ...state.subjects],
          currentSubjectId: newSubject.id,
          isSidebarOpen: false // Auto close on mobile
        }));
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
            s.id === currentSubjectId ? { ...s, aggregatedNote: content } : s
          )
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

      resetUnmergedFragmentsAndSetNewThreshold: (subjectId) => {
        set((state) => ({
          subjects: state.subjects.map((s) => 
            s.id === subjectId 
              ? { ...s, unmergedFragments: [], nextMergeThreshold: generateRandomMergeThreshold() } 
              : s
          )
        }));
      }
    }),
    {
      name: 'lingji-storage',
      storage: createJSONStorage(() => localStorage),
    }
  )
);