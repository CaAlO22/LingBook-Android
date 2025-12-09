import React, { useEffect, useRef } from 'react';
import { Fragment } from '../types';

interface Props {
  fragments: Fragment[];
}

const FragmentView: React.FC<Props> = ({ fragments }) => {
  const bottomRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [fragments]);

  if (fragments.length === 0) {
    return (
      <div className="h-full flex flex-col items-center justify-center text-stone-300 p-8">
        <div className="mb-4 text-4xl opacity-20">💭</div>
        <p>暂无片段。</p>
        <p className="text-sm mt-2">在下方输入以添加知识。</p>
      </div>
    );
  }

  return (
    <div className="px-4 py-6 space-y-4 pb-48">
      {fragments.map((f) => (
        <div key={f.id} className="flex justify-start">
          <div className="bg-white border border-stone-200 rounded-2xl rounded-tl-sm px-4 py-3 max-w-[85%] shadow-sm">
            <p className="text-stone-800 text-sm whitespace-pre-wrap">{f.content}</p>
            <p className="text-[10px] text-stone-400 mt-2 text-right">
              {new Date(f.timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
            </p>
          </div>
        </div>
      ))}
      <div ref={bottomRef} />
    </div>
  );
};

export default FragmentView;