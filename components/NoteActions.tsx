import React from 'react';
import { Edit2, Eye, Download, RotateCcw } from 'lucide-react';

interface Props {
  isEditing: boolean;
  onPrimaryClick: () => void;
  onExportPDF: () => void;
  canRollback: boolean;
  onRollback: () => void;
}

const NoteActions: React.FC<Props> = ({ isEditing, onPrimaryClick, onExportPDF, canRollback, onRollback }) => {
  return (
    <div className="flex items-center gap-2">
      <button
        onClick={onPrimaryClick}
        className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 ${
          isEditing 
            ? 'bg-stone-800 text-white hover:bg-stone-700' 
            : 'bg-white border border-stone-200 text-stone-600 hover:bg-stone-50'
        }`}
      >
        {isEditing ? (
          <>
            <Eye size={16} />
            <span>完成</span>
          </>
        ) : (
          <>
            <Edit2 size={16} />
            <span>编辑</span>
          </>
        )}
      </button>
      <button
        onClick={onRollback}
        disabled={!canRollback}
        className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 ${
          canRollback 
            ? 'bg-white border border-stone-200 text-stone-600 hover:bg-stone-50' 
            : 'bg-stone-100 border border-stone-200 text-stone-400 cursor-not-allowed'
        }`}
        title="回到上一个版本"
      >
        <RotateCcw size={16} />
        <span>回档</span>
      </button>
      <button
        onClick={onExportPDF}
        className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg transition-colors shadow-sm font-medium text-sm flex-shrink-0 bg-white border border-stone-200 text-stone-600 hover:bg-stone-50"
      >
        <Download size={16} />
        <span>导出PDF</span>
      </button>
    </div>
  );
};

export default NoteActions;
