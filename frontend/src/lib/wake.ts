import { invoke } from '@tauri-apps/api/core';

export type Wake = { heard: boolean; owner?: boolean; score?: number };
export const WAKE_CLIPS = 5;
export const STRICTNESS = { lenient: 0.2, normal: 0.3, strict: 0.4 } as const;
export type Strictness = keyof typeof STRICTNESS;

export const wakeOn = (): boolean => localStorage.getItem('ultron.handsfree') === '1';
export const setWakeOn = (on: boolean): void => localStorage.setItem('ultron.handsfree', on ? '1' : '0');
export const strictness = (): Strictness => (localStorage.getItem('ultron.strict') as Strictness) in STRICTNESS
  ? (localStorage.getItem('ultron.strict') as Strictness)
  : 'normal';

export const waitWake = (): Promise<Wake> => invoke('plugin:ultronwake|wait', { threshold: STRICTNESS[strictness()] });
export const cancelWake = (): Promise<void> => invoke<void>('plugin:ultronwake|cancel').catch(() => undefined);
export const enrollClip = (index: number): Promise<void> => invoke('plugin:ultronwake|enroll', { index });
export const forgetVoice = (): Promise<void> => invoke('plugin:ultronwake|forget');
export const voiceLearned = (): Promise<boolean> =>
  invoke<{ enrolled: boolean }>('plugin:ultronwake|status').then((r) => r.enrolled, () => false);
