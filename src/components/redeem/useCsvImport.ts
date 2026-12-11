import { useEffect, useRef, useState } from 'react';
import { useNotice } from '../../notifications';

export function useCsvImport(invalidate: () => void) {
  const [content, setContent] = useState('');
  const [filename, setFilename] = useState('');
  const [reading, setReading] = useState(false);
  const revision = useRef(0);
  const { error } = useNotice();
  useEffect(
    () => () => {
      revision.current += 1;
    },
    [],
  );
  const reset = () => {
    revision.current += 1;
    setContent('');
    setFilename('');
    setReading(false);
  };
  const select = async (file?: File) => {
    invalidate();
    reset();
    if (!file) return;
    const current = revision.current;
    setFilename(file.name);
    setReading(true);
    try {
      const text = await file.text();
      if (current === revision.current) setContent(text);
    } catch (failure) {
      if (current === revision.current) {
        setFilename('');
        error(failure, '读取 CSV 失败');
      }
    } finally {
      if (current === revision.current) setReading(false);
    }
  };
  return { content, filename, reading, select, reset };
}
