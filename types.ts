export type APIProvider = 'openai' | 'doubao' | 'xiaomi';

export interface AISettings {
  provider: APIProvider;
  baseUrl: string;
  apiKey: string;
  modelName: string;
  enableThinking?: boolean;
}

export interface Fragment {
  id: string;
  content: string;
  timestamp: number;
}

export interface Subject {
  id: string;
  title: string;
  fragments: Fragment[]; // 所有片段，包括已聚合和未聚合的，用于显示
  unmergedFragments: Fragment[]; // 等待批处理聚合的片段
  aggregatedNote: string;
  prevAggregatedNote?: string;
  studyPlan: string;
  createdAt: number;
}

export interface AppState {
  // Settings
  settings: AISettings;
  setSettings: (settings: AISettings) => void;
  
  // Data
  subjects: Subject[];
  currentSubjectId: string | null;
  addSubject: (title: string) => void;
  deleteSubject: (id: string) => void;
  renameSubject: (id: string, title: string) => void;
  importSubject: (subject: Subject) => void; // New method
  setCurrentSubject: (id: string | null) => void;
  
  // Active Subject Operations
  addFragment: (content: string) => boolean; // 返回是否应该触发批处理聚合
  updateAggregatedNote: (content: string) => void;
  rollbackAggregatedNote: () => void;
  updateStudyPlan: (content: string) => void;
  completeBatchMerge: (subjectId: string, mergedFragmentIds: string[]) => void; // 修复：只移除已合并的片段，避免竞态条件导致的新片段丢失
  updateFragment: (subjectId: string, fragmentId: string, content: string) => void;
  deleteFragment: (subjectId: string, fragmentId: string) => void;
  
  // UI State
  isSidebarOpen: boolean;
  toggleSidebar: () => void;
  isProcessing: boolean;
  processingMessage: string | null; // 新增：具体的处理消息
  setIsProcessing: (loading: boolean, message?: string) => void; // 更新：支持传入消息
  processingStreamLine: string | null;
  setProcessingStream: (text: string | null) => void;
  processingLastUpdate: number | null;
}
