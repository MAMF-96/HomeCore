import { useMemo, useState } from 'react';
import { Check, Copy, Download, FileCode2, FolderTree } from 'lucide-react';
import { KMP_CORE_FILES } from '../data/kmpProjectFiles';
import { KMP_LOGIC_AND_UI_FILES } from '../data/kmpUiFiles';
import { STRINGS } from '../i18n/strings';
import type { KmpFileEntry, Language } from '../types/smartHome';

interface KmpCodeExplorerProps {
  language: Language;
}

const ALL_FILES: KmpFileEntry[] = [...KMP_CORE_FILES, ...KMP_LOGIC_AND_UI_FILES];

export function KmpCodeExplorer({ language }: KmpCodeExplorerProps) {
  const t = STRINGS[language];
  const [selectedPath, setSelectedPath] = useState(ALL_FILES[0].path);
  const [category, setCategory] = useState<'ALL' | KmpFileEntry['category']>('ALL');
  const [copiedPath, setCopiedPath] = useState<string | null>(null);

  const filtered = useMemo(
    () => ALL_FILES.filter((f) => category === 'ALL' || f.category === category),
    [category]
  );

  const activeFile = useMemo(
    () => ALL_FILES.find((f) => f.path === selectedPath) ?? ALL_FILES[0],
    [selectedPath]
  );

  const copyCode = async () => {
    try {
      await navigator.clipboard.writeText(activeFile.code);
      setCopiedPath(activeFile.path);
      setTimeout(() => setCopiedPath(null), 1500);
    } catch {
      // ignore
    }
  };

  const downloadSingle = () => {
    const filename = activeFile.path.split('/').pop() ?? 'file.txt';
    const blob = new Blob([activeFile.code], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    a.click();
    URL.revokeObjectURL(url);
  };

  const downloadBundle = () => {
    const md = ALL_FILES.map(
      (f) => `## \`${f.path}\`\n\n${f.summary}\n\n\`\`\`${f.language}\n${f.code}\n\`\`\`\n`
    ).join('\n---\n\n');
    const blob = new Blob([`# HomeCore KMP — Compose Multiplatform Source Bundle\n\n${md}`], {
      type: 'text/markdown;charset=utf-8',
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = 'homecore-kmp-source-bundle.md';
    a.click();
    URL.revokeObjectURL(url);
  };

  return (
    <div className="space-y-6">
      <div className="flex flex-col sm:flex-row sm:items-end justify-between gap-4">
        <div>
          <h1 className="font-display text-2xl font-semibold tracking-tight text-slate-900 dark:text-white">
            {t.codeTitle}
          </h1>
          <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
            {t.codeSubtitle}
          </p>
        </div>

        <button
          type="button"
          onClick={downloadBundle}
          className="flex items-center justify-center gap-2 rounded-xl bg-amber-500 px-4 py-2.5 text-xs font-semibold text-slate-950 hover:bg-amber-400 transition-colors whitespace-nowrap shrink-0"
        >
          <Download className="h-4 w-4" />
          {t.downloadAll} ({ALL_FILES.length})
        </button>
      </div>

      {/* Category segmented filter */}
      <div className="flex flex-wrap items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1 w-fit">
        {(['ALL', 'Gradle', 'Common', 'Android', 'iOS', 'Desktop', 'UI'] as const).map((cat) => (
          <button
            key={cat}
            type="button"
            onClick={() => setCategory(cat)}
            className={[
              'rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
              category === cat
                ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white',
            ].join(' ')}
          >
            {cat}
          </button>
        ))}
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-12 gap-5 items-start">
        {/* File Tree */}
        <div className="glass-surface lg:col-span-4 rounded-2xl p-3 space-y-1 max-h-[620px] overflow-y-auto">
          <div className="flex items-center gap-2 px-3 py-2 text-xs font-medium text-slate-500 dark:text-slate-400">
            <FolderTree className="h-3.5 w-3.5" />
            Project Tree
          </div>
          {filtered.map((file) => {
            const active = file.path === activeFile.path;
            const shortName = file.path.split('/').pop() ?? file.path;
            return (
              <button
                key={file.path}
                type="button"
                onClick={() => setSelectedPath(file.path)}
                className={[
                  'flex w-full items-start gap-2.5 rounded-xl px-3 py-2.5 text-start transition-colors',
                  active
                    ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                    : 'text-slate-700 dark:text-slate-300 hover:bg-slate-200/60 dark:hover:bg-white/6',
                ].join(' ')}
              >
                <FileCode2 className="mt-0.5 h-4 w-4 shrink-0" />
                <div className="min-w-0 flex-1">
                  <p className="text-xs font-medium truncate">{shortName}</p>
                  <p className="mt-0.5 text-[11px] text-slate-500 dark:text-slate-400 truncate" dir="ltr">
                    {file.category} · {file.language}
                  </p>
                </div>
              </button>
            );
          })}
        </div>

        {/* Code Viewer */}
        <div className="glass-surface-strong lg:col-span-8 rounded-2xl overflow-hidden">
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200/70 dark:border-white/8 px-4 py-3">
            <div className="min-w-0" dir="ltr">
              <p className="font-mono text-xs font-medium text-slate-900 dark:text-slate-100 truncate">
                {activeFile.path}
              </p>
              <p className="mt-0.5 text-[11px] text-slate-500 dark:text-slate-400">
                {activeFile.summary}
              </p>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <button
                type="button"
                onClick={copyCode}
                className="flex items-center gap-1.5 rounded-lg border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-3 py-1.5 text-xs font-medium text-slate-800 dark:text-slate-100 hover:bg-slate-200/70 dark:hover:bg-white/12 whitespace-nowrap"
              >
                {copiedPath === activeFile.path ? (
                  <Check className="h-3.5 w-3.5 text-emerald-500" />
                ) : (
                  <Copy className="h-3.5 w-3.5" />
                )}
                {copiedPath === activeFile.path ? t.copied : t.copyFile}
              </button>
              <button
                type="button"
                onClick={downloadSingle}
                className="flex items-center gap-1.5 rounded-lg border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-3 py-1.5 text-xs font-medium text-slate-800 dark:text-slate-100 hover:bg-slate-200/70 dark:hover:bg-white/12 whitespace-nowrap"
              >
                <Download className="h-3.5 w-3.5" />
                {t.downloadFile}
              </button>
            </div>
          </div>

          <pre
            dir="ltr"
            className="max-h-[540px] overflow-auto bg-[#070A0F] p-5 font-mono text-[12px] leading-relaxed text-slate-200"
          >
            <code>{activeFile.code}</code>
          </pre>
        </div>
      </div>
    </div>
  );
}
