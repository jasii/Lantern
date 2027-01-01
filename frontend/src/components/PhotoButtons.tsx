import { useEffect, useRef, useState } from "react";
import { PhotoCropDialog } from "./PhotoCropDialog";
import { AVATAR_ACCEPT, avatarPhotoProblem } from "../lib/avatarPhoto";

interface Props {
  hasPhoto: boolean;
  busy?: boolean;
  /** Called with the cropped square JPEG, once the user confirms the crop. */
  onPick: (file: File) => void;
  onRemove: () => void;
}

/** "Upload photo" and "Remove photo", with the file checked before it is sent. */
export function PhotoButtons({ hasPhoto, busy = false, onPick, onRemove }: Props) {
  const input = useRef<HTMLInputElement>(null);
  const upload = useRef<HTMLButtonElement>(null);
  const [problem, setProblem] = useState("");
  // A file that passed the type and size check, waiting in the crop dialog.
  const [cropping, setCropping] = useState<File | null>(null);

  const wasCropping = useRef(false);
  const closeCrop = () => setCropping(null);
  // Once the crop dialog is gone, focus goes back to the button that started it.
  useEffect(() => {
    if (cropping) wasCropping.current = true;
    else if (wasCropping.current) {
      wasCropping.current = false;
      upload.current?.focus();
    }
  }, [cropping]);

  return (
    <>
      <div className="photo-buttons">
        <input
          ref={input}
          type="file"
          className="sr-only"
          accept={AVATAR_ACCEPT}
          tabIndex={-1}
          aria-label="Photo file"
          onChange={(e) => {
            const file = e.target.files?.[0];
            e.target.value = "";
            if (!file) return;
            const bad = avatarPhotoProblem(file);
            setProblem(bad ?? "");
            if (!bad) setCropping(file);
          }}
        />
        <button ref={upload} type="button" className="back-btn photo-btn" disabled={busy} onClick={() => input.current?.click()}>
          {hasPhoto ? "Change photo" : "Upload photo"}
        </button>
        {hasPhoto && (
          <button type="button" className="back-btn photo-btn" disabled={busy} onClick={() => (setProblem(""), onRemove())}>
            Remove photo
          </button>
        )}
      </div>
      {cropping && (
        <PhotoCropDialog
          file={cropping}
          onCancel={closeCrop}
          onConfirm={(cropped) => {
            closeCrop();
            onPick(cropped);
          }}
        />
      )}
      {problem && <span className="summary-hint photo-problem" role="alert">{problem}</span>}
    </>
  );
}
