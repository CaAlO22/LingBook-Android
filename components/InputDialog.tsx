import React, { useState, useEffect } from 'react';
import { createPortal } from 'react-dom';
import { X } from 'lucide-react';

interface Props {
  isOpen: boolean;
  title?: string;
  label?: string;
  defaultValue?: string;
  placeholder?: string;
  confirmText?: string;
  cancelText?: string;
  multiline?: boolean;
  allowEmpty?: boolean;
  onConfirm: (value: string) => void;
  onCancel: () => void;
}

const InputDialog: React.FC<Props> = ({
  isOpen,
  title = '输入',
  label,
  defaultValue = '',
  placeholder,
  confirmText = '确定',
  cancelText = '取消',
  multiline = false,
  allowEmpty = false,
  onConfirm,
  onCancel,
}) => {
  const [value, setValue] = useState(defaultValue);
  useEffect(() => {
    if (isOpen) setValue(defaultValue || '');
  }, [isOpen, defaultValue]);
  if (!isOpen) return null;
  const disabled = !allowEmpty && value.trim().length === 0;
  const handleKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (e.key === 'Escape') onCancel();
    if (e.key === 'Enter' && (!disabled || allowEmpty)) {
      if (!multiline || e.ctrlKey) onConfirm(value.trim());
    }
  };
  return createPortal(
    <div className="fixed inset-0 z-[60] flex items-center justify-center bg-black/30 backdrop-blur-sm p-4" onKeyDown={handleKeyDown} tabIndex={-1}>
      <div className="bg-white rounded-2xl shadow-xl w-full max-w-sm p-6">
        <div className="flex justify-between items-center mb-4">
          <h3 className="text-lg font-bold text-gray-800">{title}</h3>
          <button onClick={onCancel} className="p-1 hover:bg-gray-100 rounded-full">
            <X size={18} className="text-gray-500" />
          </button>
        </div>
        {label && <label className="block text-sm font-medium text-gray-700 mb-1">{label}</label>}
        {multiline ? (
          <textarea
            value={value}
            autoFocus
            rows={6}
            onChange={(e) => setValue(e.target.value)}
            placeholder={placeholder}
            className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none font-mono text-sm leading-relaxed"
          />
        ) : (
          <input
            type="text"
            value={value}
            autoFocus
            onChange={(e) => setValue(e.target.value)}
            placeholder={placeholder}
            className="w-full p-2 border border-gray-300 rounded-lg focus:ring-2 focus:ring-stone-400 focus:outline-none"
          />
        )}
        <div className="mt-6 flex justify-end gap-2">
          <button onClick={onCancel} className="px-3 py-2 bg-gray-100 text-gray-700 rounded-lg hover:bg-gray-200">
            {cancelText}
          </button>
          <button
            onClick={() => onConfirm(value.trim())}
            disabled={disabled}
            className={`px-3 py-2 rounded-lg ${disabled ? 'bg-stone-300 text-white' : 'bg-stone-800 text-white hover:bg-stone-700'}`}
          >
            {confirmText}
          </button>
        </div>
      </div>
    </div>,
    document.body
  );
};

export default InputDialog;
