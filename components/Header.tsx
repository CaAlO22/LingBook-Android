import React, { useEffect, useState } from 'react';
import { ChevronLeft, Search, Download, Settings as SettingsIcon } from 'lucide-react';

interface Props {
  title: string;
  onBack: () => void;
  onExport: () => void;
  onOpenSettings: () => void;
  searchQuery: string;
  setSearchQuery: (query: string) => void;
}

const Header: React.FC<Props> = ({ 
  title, 
  onBack, 
  onExport, 
  onOpenSettings, 
  searchQuery, 
  setSearchQuery 
}) => {
  const [now, setNow] = useState(new Date());
  useEffect(() => {
    const id = setInterval(() => setNow(new Date()), 1000);
    return () => clearInterval(id);
  }, []);
  return (
    <header className="h-14 flex items-center justify-between px-4 border-b border-stone-100 bg-paper/50 backdrop-blur z-20">
      <div className="flex items-center gap-3 min-w-0">
        <button 
          onClick={onBack} 
          className="flex items-center gap-1 pr-3 pl-1 py-1.5 hover:bg-stone-100 rounded-lg text-stone-600 transition-colors flex-shrink-0"
          title="返回学科列表"
        >
          <ChevronLeft size={22} />
          <span className="text-sm font-medium">返回</span>
        </button>
        <h2 className="font-serif font-bold text-lg text-stone-800 truncate max-w-[150px] sm:max-w-md">
          {title}
        </h2>
      </div>

      <div className="flex items-center gap-2 flex-shrink-0">
        <div className="hidden sm:block text-xs text-stone-500 font-mono pr-2" title="当前时间">
          {now.toLocaleString()}
        </div>
        <div className="relative">
           <Search size={16} className="absolute left-2 top-2 text-stone-400" />
           <input 
             type="text" 
             placeholder="搜索..." 
             value={searchQuery}
             onChange={(e) => setSearchQuery(e.target.value)}
             className="pl-8 pr-4 py-1.5 bg-stone-100 rounded-full text-sm focus:outline-none focus:ring-1 focus:ring-stone-300 w-32 focus:w-48 sm:w-48 sm:focus:w-64 lg:w-64 lg:focus:w-80 transition-all"
           />
        </div>
        
        <button 
          onClick={onExport} 
          className="p-2 hover:bg-stone-100 rounded-full text-stone-500"
          title="导出"
        >
          <Download size={20} />
        </button>

        <button onClick={onOpenSettings} className="p-2 hover:bg-stone-100 rounded-full text-stone-500">
          <SettingsIcon size={20} />
        </button>
      </div>
    </header>
  );
};

export default Header;
