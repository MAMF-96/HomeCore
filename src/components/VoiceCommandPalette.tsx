import { useState } from 'react';
import { Mic, MicOff, Send, X } from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type { Language } from '../types/smartHome';

interface VoiceCommandPaletteProps {
  open: boolean;
  language: Language;
  onClose: () => void;
  onExecute: (phrase: string) => void;
}

const SAMPLE_PHRASES = [
  'Turn on living room light',
  'Set AC to 22',
  'Dim living room light to 35%',
  'Movie Night',
  'شغل نور الصالة',
  'خلي التكييف على 21',
  'اطفي المكيف',
];

interface SpeechRecognitionInstance {
  lang: string;
  interimResults: boolean;
  maxAlternatives: number;
  start: () => void;
  stop: () => void;
  onresult: ((ev: { results: ArrayLike<ArrayLike<{ transcript: string }>> }) => void) | null;
  onerror: (() => void) | null;
  onend: (() => void) | null;
}

export function VoiceCommandPalette({
  open,
  language,
  onClose,
  onExecute,
}: VoiceCommandPaletteProps) {
  const t = STRINGS[language];
  const [text, setText] = useState('');
  const [listening, setListening] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  if (!open) return null;

  const startVoice = () => {
    const win = window as unknown as {
      SpeechRecognition?: new () => SpeechRecognitionInstance;
      webkitSpeechRecognition?: new () => SpeechRecognitionInstance;
    };
    const SpeechRec = win.SpeechRecognition ?? win.webkitSpeechRecognition;
    if (!SpeechRec) {
      setNotice(t.voiceUnsupported);
      return;
    }

    setNotice(null);
    const recognition = new SpeechRec();
    recognition.lang = language === 'ar' ? 'ar-SA' : 'en-US';
    recognition.interimResults = false;
    recognition.maxAlternatives = 1;
    setListening(true);

    recognition.onresult = (event) => {
      const transcript = event.results?.[0]?.[0]?.transcript ?? '';
      if (transcript) {
        setText(transcript);
        onExecute(transcript);
        onClose();
      }
      setListening(false);
    };
    recognition.onerror = () => {
      setListening(false);
      setNotice(t.voiceUnsupported);
    };
    recognition.onend = () => {
      setListening(false);
    };
    try {
      recognition.start();
    } catch {
      setListening(false);
    }
  };

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    if (!text.trim()) return;
    onExecute(text.trim());
    setText('');
    onClose();
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center bg-black/60 backdrop-blur-sm px-4 pt-20 sm:pt-28"
      onClick={onClose}
    >
      <div
        className="glass-surface-strong w-full max-w-xl rounded-2xl p-6 shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between gap-4">
          <h2 className="font-display text-lg font-semibold text-slate-900 dark:text-white">
            {t.voiceCommand}
          </h2>
          <button
            type="button"
            onClick={onClose}
            aria-label="Close"
            className="flex h-9 w-9 items-center justify-center rounded-xl text-slate-500 hover:bg-slate-200/70 dark:text-slate-400 dark:hover:bg-white/10"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <p className="mt-1.5 text-xs text-slate-500 dark:text-slate-400">
          {t.voiceHint}
        </p>

        <form onSubmit={handleSubmit} className="mt-4 flex items-center gap-2">
          <button
            type="button"
            onClick={startVoice}
            aria-label={t.voiceCommand}
            className={[
              'flex h-11 w-11 shrink-0 items-center justify-center rounded-xl border transition-colors',
              listening
                ? 'border-amber-400 bg-amber-500 text-slate-950'
                : 'border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/6 text-slate-700 dark:text-slate-200 hover:bg-slate-200 dark:hover:bg-white/12',
            ].join(' ')}
          >
            {listening ? <MicOff className="h-4 w-4" /> : <Mic className="h-4 w-4" />}
          </button>

          <input
            type="text"
            autoFocus
            value={text}
            onChange={(e) => setText(e.target.value)}
            placeholder={listening ? t.listening : t.voicePlaceholder}
            className="h-11 flex-1 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/70 px-3.5 text-sm text-slate-900 dark:text-slate-100 placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-amber-500/70"
          />

          <button
            type="submit"
            className="flex h-11 items-center gap-1.5 rounded-xl bg-amber-500 px-4 text-sm font-semibold text-slate-950 hover:bg-amber-400 transition-colors whitespace-nowrap shrink-0"
          >
            <Send className="h-3.5 w-3.5" />
            {t.runCommand}
          </button>
        </form>

        {notice && (
          <p className="mt-2.5 text-xs text-amber-600 dark:text-amber-300">{notice}</p>
        )}

        <div className="mt-5">
          <div className="flex flex-wrap gap-2">
            {SAMPLE_PHRASES.map((phrase) => (
              <button
                key={phrase}
                type="button"
                onClick={() => {
                  onExecute(phrase);
                  onClose();
                }}
                className="rounded-lg border border-slate-300/70 dark:border-white/10 bg-slate-100/80 dark:bg-white/5 px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-slate-200 hover:border-amber-500/60 hover:text-amber-600 dark:hover:text-amber-300 transition-colors"
              >
                {phrase}
              </button>
            ))}
          </div>
        </div>
      </div>
    </div>
  );
}
