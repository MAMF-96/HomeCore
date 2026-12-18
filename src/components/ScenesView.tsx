import { useState } from 'react';
import { Film, Moon, Play, Plus, Shield, Sun } from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type { AutomationRule, Language, SmartScene } from '../types/smartHome';

interface ScenesViewProps {
  scenes: SmartScene[];
  rules: AutomationRule[];
  language: Language;
  onTriggerScene: (scene: SmartScene) => void;
  onToggleRule: (ruleId: string) => void;
  onAddRule: (rule: AutomationRule) => void;
}

export function ScenesView({
  scenes,
  rules,
  language,
  onTriggerScene,
  onToggleRule,
  onAddRule,
}: ScenesViewProps) {
  const t = STRINGS[language];
  const [showAdd, setShowAdd] = useState(false);
  const [name, setName] = useState('');
  const [condition, setCondition] = useState('');
  const [action, setAction] = useState('');

  const handleCreate = (e: React.FormEvent) => {
    e.preventDefault();
    if (!name.trim() || !condition.trim() || !action.trim()) return;
    onAddRule({
      id: `rule-${Date.now()}`,
      name: name.trim(),
      nameAr: name.trim(),
      conditionText: condition.trim(),
      conditionTextAr: condition.trim(),
      actionText: action.trim(),
      actionTextAr: action.trim(),
      enabled: true,
      protocol: 'Local LAN',
      triggerCount: 0,
    });
    setName('');
    setCondition('');
    setAction('');
    setShowAdd(false);
  };

  return (
    <div className="space-y-8">
      {/* Scenes section */}
      <section>
        <h1 className="font-display text-2xl font-semibold tracking-tight text-slate-900 dark:text-white">
          {t.scenesTitle}
        </h1>
        <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
          {t.scenesSubtitle}
        </p>

        <div className="mt-5 grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
          {scenes.map((scene) => {
            const Icon =
              scene.icon === 'sun'
                ? Sun
                : scene.icon === 'film'
                ? Film
                : scene.icon === 'shield'
                ? Shield
                : Moon;
            return (
              <div
                key={scene.id}
                className="glass-surface flex flex-col justify-between rounded-2xl p-5"
              >
                <div>
                  <div className="flex h-11 w-11 items-center justify-center rounded-xl bg-amber-500/15 text-amber-600 dark:text-amber-300">
                    <Icon className="h-5 w-5" strokeWidth={1.9} />
                  </div>
                  <h3 className="mt-4 font-display text-base font-semibold text-slate-900 dark:text-white">
                    {language === 'ar' ? scene.nameAr : scene.name}
                  </h3>
                  <p className="mt-1.5 text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                    {language === 'ar' ? scene.descriptionAr : scene.description}
                  </p>
                </div>

                <div className="mt-5 flex items-center justify-between gap-2 pt-3 border-t border-slate-200/70 dark:border-white/8">
                  <span className="text-xs text-slate-500 dark:text-slate-400 tabular-nums">
                    {scene.actions.length} actions
                    {scene.lastTriggered ? ` · ${scene.lastTriggered}` : ''}
                  </span>
                  <button
                    type="button"
                    onClick={() => onTriggerScene(scene)}
                    className="flex items-center gap-1.5 rounded-xl bg-amber-500 px-3.5 py-2 text-xs font-semibold text-slate-950 hover:bg-amber-400 transition-colors whitespace-nowrap"
                  >
                    <Play className="h-3.5 w-3.5" fill="currentColor" />
                    {t.runScene}
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      </section>

      {/* Automation rules */}
      <section>
        <div className="flex items-center justify-between gap-4">
          <h2 className="font-display text-lg font-semibold text-slate-900 dark:text-white">
            {t.automationTitle}
          </h2>
          <button
            type="button"
            onClick={() => setShowAdd((s) => !s)}
            className="flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-3.5 py-2 text-xs font-medium text-slate-800 dark:text-slate-100 hover:bg-slate-200/70 dark:hover:bg-white/12 transition-colors whitespace-nowrap"
          >
            <Plus className="h-3.5 w-3.5" />
            {t.addRule}
          </button>
        </div>

        {showAdd && (
          <form
            onSubmit={handleCreate}
            className="glass-surface mt-4 grid grid-cols-1 md:grid-cols-3 gap-3 rounded-2xl p-4"
          >
            <input
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="Rule name (e.g. Night Hallway)"
              className="h-10 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
            <input
              type="text"
              value={condition}
              onChange={(e) => setCondition(e.target.value)}
              placeholder="IF condition (e.g. IF Bedroom > 25°C)"
              className="h-10 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
            <div className="flex gap-2">
              <input
                type="text"
                value={action}
                onChange={(e) => setAction(e.target.value)}
                placeholder="THEN action"
                className="h-10 flex-1 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
              />
              <button
                type="submit"
                className="rounded-xl bg-amber-500 px-4 text-xs font-semibold text-slate-950 hover:bg-amber-400 whitespace-nowrap"
              >
                Save
              </button>
            </div>
          </form>
        )}

        <div className="glass-surface mt-4 divide-y divide-slate-200/70 dark:divide-white/8 rounded-2xl">
          {rules.map((rule) => (
            <div
              key={rule.id}
              className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 p-5"
            >
              <div className="min-w-0">
                <div className="flex items-center gap-2">
                  <h3 className="font-display text-sm font-semibold text-slate-900 dark:text-white">
                    {language === 'ar' ? rule.nameAr : rule.name}
                  </h3>
                  <span className="text-xs text-slate-500 dark:text-slate-400">
                    · {rule.protocol} · <span className="tabular-nums">{rule.triggerCount}</span> runs
                  </span>
                </div>
                <p className="mt-1 text-xs text-slate-600 dark:text-slate-300">
                  {language === 'ar' ? rule.conditionTextAr : rule.conditionText}{' '}
                  <span className="text-amber-600 dark:text-amber-400 font-medium">
                    → {language === 'ar' ? rule.actionTextAr : rule.actionText}
                  </span>
                </p>
              </div>

              <button
                type="button"
                role="switch"
                aria-checked={rule.enabled}
                onClick={() => onToggleRule(rule.id)}
                className={[
                  'relative h-7 w-12 shrink-0 rounded-full transition-colors duration-200 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-amber-500',
                  rule.enabled ? 'bg-amber-500' : 'bg-slate-300 dark:bg-white/15',
                ].join(' ')}
              >
                <span
                  className={[
                    'block h-5 w-5 rounded-full bg-white shadow transition-transform duration-200',
                    rule.enabled
                      ? language === 'ar'
                        ? '-translate-x-1'
                        : 'translate-x-6'
                      : language === 'ar'
                      ? '-translate-x-6'
                      : 'translate-x-1',
                  ].join(' ')}
                />
              </button>
            </div>
          ))}
        </div>
      </section>
    </div>
  );
}
