import { Combobox } from "../components/Combobox";
import type { DetailsForm } from "../lib/cardsCreate";
import { Sheet } from "./Sheet";

const AGE_OPTIONS = ["0-3", "3-5", "4-7", "6-9", "8-12", "12+"];

interface Props {
  form: DetailsForm;
  onChange: (change: Partial<DetailsForm>) => void;
  categories: readonly string[];
  languages: readonly string[];
  onClose: () => void;
}

export function DetailsSheet({ form, onChange, categories, languages, onClose }: Props) {
  return (
    <Sheet title="Details" onClose={onClose}>
      <div className="cc-fields">
        <Combobox label="Category" value={form.category} onChange={(category) => onChange({ category })} options={categories} maxLength={200} />
        <Combobox label="Age" value={form.age} onChange={(age) => onChange({ age })} options={AGE_OPTIONS} maxLength={200} placeholder="4-7" />
        <Combobox label="Language" value={form.language} onChange={(language) => onChange({ language })} options={languages} maxLength={50} placeholder="English" />
        <label className="cc-field">
          <span className="cc-label">Description</span>
          <textarea className="adm-input abs-review-desc" rows={4} maxLength={5000} value={form.description} onChange={(e) => onChange({ description: e.target.value })} />
        </label>
      </div>
    </Sheet>
  );
}
