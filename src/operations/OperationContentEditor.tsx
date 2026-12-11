const blockTypes = {
  HEADING: '标题',
  PARAGRAPH: '段落',
  BULLET: '列表项',
} as const;

export type MessageBlock = { type: keyof typeof blockTypes; text: string };

export function OperationContentEditor({
  label,
  placeholder,
  text,
  blocks,
  onChange,
}: {
  label: string;
  placeholder?: string;
  text: string;
  blocks?: MessageBlock[];
  onChange: (text?: string, blocks?: MessageBlock[]) => void;
}) {
  const editBlock = (index: number, patch: Partial<MessageBlock>) =>
    onChange(
      undefined,
      blocks?.map((block, current) => (index === current ? { ...block, ...patch } : block)),
    );

  return (
    <fieldset className="field-card">
      <legend>{label}</legend>
      <label>
        正文格式
        <select
          value={blocks ? 'structured' : 'plain'}
          onChange={(event) => {
            if (event.target.value === 'structured') onChange(undefined, [{ type: 'PARAGRAPH', text }]);
            else
              onChange(
                blocks?.map((block) => (block.type === 'BULLET' ? `• ${block.text}` : block.text)).join('\n\n') ?? '',
              );
          }}
        >
          <option value="plain">纯文本</option>
          <option value="structured">结构化正文</option>
        </select>
      </label>
      {blocks ? (
        <>
          {blocks.map((block, index) => (
            <fieldset key={index} className="field-card">
              <legend>第 {index + 1} 节</legend>
              <label>
                类型
                <select
                  value={block.type}
                  onChange={(event) => editBlock(index, { type: event.target.value as MessageBlock['type'] })}
                >
                  {Object.entries(blockTypes).map(([value, title]) => (
                    <option key={value} value={value}>
                      {title}
                    </option>
                  ))}
                </select>
              </label>
              <label>
                内容
                <textarea
                  rows={block.type === 'PARAGRAPH' ? 3 : 1}
                  maxLength={4000}
                  value={block.text}
                  onChange={(event) => editBlock(index, { text: event.target.value })}
                />
              </label>
              <button
                type="button"
                className="outline"
                disabled={blocks.length === 1}
                onClick={() =>
                  onChange(
                    undefined,
                    blocks.filter((_, row) => row !== index),
                  )
                }
              >
                删除本节
              </button>
            </fieldset>
          ))}
          <button
            type="button"
            className="outline"
            disabled={blocks.length >= 20}
            onClick={() => onChange(undefined, [...blocks, { type: 'PARAGRAPH', text: '' }])}
          >
            添加正文段落
          </button>
        </>
      ) : (
        <textarea
          aria-label={label}
          rows={5}
          value={text}
          placeholder={placeholder}
          onChange={(event) => onChange(event.target.value)}
        />
      )}
    </fieldset>
  );
}
