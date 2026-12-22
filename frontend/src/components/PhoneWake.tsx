import { useEffect, useState } from 'react';
import { WAKE_CLIPS, enrollClip, forgetVoice, setWakeOn, strictness, voiceLearned, type Strictness } from '../lib/wake';

/** Settings on the phone: hands-free "Ultron", and learning the owner's voice. */
export function PhoneWake({ on, onChange, onBusy, note }: { on: boolean; onChange: (on: boolean) => void; onBusy: (busy: boolean) => void; note: string }) {
  const [learned, setLearned] = useState(false);
  const [status, setStatus] = useState('');
  const [busy, setBusy] = useState(false);
  const [strict, setStrict] = useState<Strictness>(strictness);
  useEffect(() => void voiceLearned().then(setLearned), []);

  const learn = async () => {
    setBusy(true);
    onBusy(true);
    try {
      await new Promise((r) => setTimeout(r, 500)); // let the wake listener free the microphone
      for (let i = 0; i < WAKE_CLIPS; i++) {
        setStatus(`${i + 1}/${WAKE_CLIPS}: თქვი „Ultron… Ultron“ (3 წამი)`);
        await enrollClip(i);
        await new Promise((r) => setTimeout(r, 700));
      }
      setStatus('ხმა დამახსოვრებულია ✓');
      setLearned(true);
    } catch (e) {
      setStatus(String((e as Error)?.message ?? e));
    } finally {
      setBusy(false);
      onBusy(false);
    }
  };

  return (
    <fieldset>
      <legend>ხელის შეუხებლად</legend>
      <label className="jv-check">
        <input
          type="checkbox"
          checked={on}
          onChange={(e) => {
            setWakeOn(e.target.checked);
            onChange(e.target.checked);
          }}
        />
        თქვი „Ultron“ (მუშაობს, სანამ აპი ეკრანზეა)
      </label>
      <button className="jv-reset" disabled={busy} onClick={() => void learn()}>
        {learned ? 'ხმის თავიდან სწავლება' : 'ასწავლე ჩემი ხმა'}
      </button>
      {learned && (
        <button className="jv-reset" disabled={busy} onClick={() => void forgetVoice().then(() => (setLearned(false), setStatus('ხმა წაშლილია')))}>
          ხმის წაშლა
        </button>
      )}
      <label>
        ხმის შემოწმება
        <select
          value={strict}
          onChange={(e) => {
            localStorage.setItem('ultron.strict', e.target.value);
            setStrict(e.target.value as Strictness);
          }}
        >
          <option value="lenient">რბილი</option>
          <option value="normal">ჩვეულებრივი</option>
          <option value="strict">მკაცრი</option>
        </select>
      </label>
      <p className="jv-hint" role="status">{status || note}</p>
    </fieldset>
  );
}
