export type APIProvider = 'gemini' | 'openai';

export interface AISettings {
  provider: APIProvider;
  baseUrl: string;
  apiKey: string;
  modelName: string;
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
  nextMergeThreshold: number; // unmergedFragments 达到此长度时触发聚合
  aggregatedNote: string;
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
  setCurrentSubject: (id: string | null) => void;
  
  // Active Subject Operations
  addFragment: (content: string) => boolean; // 返回是否应该触发批处理聚合
  updateAggregatedNote: (content: string) => void;
  updateStudyPlan: (content: string) => void;
  resetUnmergedFragmentsAndSetNewThreshold: (subjectId: string) => void; // 新增：聚合后重置未聚合片段并设置新阈值
  
  // UI State
  isSidebarOpen: boolean;
  toggleSidebar: () => void;
  isProcessing: boolean;
  setIsProcessing: (loading: boolean) => void;
}