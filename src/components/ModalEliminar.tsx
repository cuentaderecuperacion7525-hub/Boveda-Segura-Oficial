import React from 'react';

export interface ModalEliminarProps {
  isOpen: boolean;
  onClose: () => void;
  onConfirmar: () => void;
  isDeleting?: boolean;
  title?: string;
  message?: React.ReactNode;
  confirmLabel?: string;
  cancelLabel?: string;
  loadingLabel?: string;
}

/**
 * Diálogo unificado de confirmación de eliminación con diseño Material 3 oscuro
 * (exactamente igual al diseño Android de referencia).
 */
export const ModalEliminar: React.FC<ModalEliminarProps> = ({
  isOpen,
  onClose,
  onConfirmar,
  isDeleting = false,
  title = '¿Mover a la papelera?',
  message = 'Podrás restaurarlo durante 30 días. Después se eliminará definitivamente.',
  confirmLabel = 'Mover',
  cancelLabel = 'Cancelar',
  loadingLabel = 'Moviendo...',
}) => {
  if (!isOpen) return null;

  return (
    <div
      onClick={() => {
        if (!isDeleting) onClose();
      }}
      className="m3-dialog-backdrop fixed inset-0 z-[70] bg-[#0B0B0D]/88 flex items-center justify-center px-6 select-none"
    >
      <div
        onClick={(e) => e.stopPropagation()}
        className="m3-dialog-card w-full max-w-[328px] bg-[#2B2930] rounded-[28px] px-6 pt-6 pb-5 font-[Roboto,system-ui,-apple-system,sans-serif] animate-in fade-in zoom-in-95 duration-200"
      >
        <div className="flex justify-center mb-4">
          <svg
            className="m3-dialog-icon w-6 h-6 text-[#CAC4D0]"
            viewBox="0 0 24 24"
            fill="currentColor"
            aria-hidden="true"
          >
            <path d="M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z" />
          </svg>
        </div>
        <h3 className="m3-dialog-title text-[24px] font-normal text-[#E6E0E9] leading-[32px] tracking-[-0.01em] text-center mb-4">
          {title}
        </h3>
        <div className="m3-dialog-body text-[15px] font-normal text-[#CAC4D0] leading-[22px] text-left mb-6">
          {message}
        </div>
        <div className="flex items-center justify-end gap-6 pt-1">
          <button
            type="button"
            onClick={onClose}
            disabled={isDeleting}
            className="m3-dialog-cancel h-[40px] px-2 bg-transparent text-[#D0BCFF] text-[15px] font-medium flex items-center justify-center cursor-pointer active:opacity-70 transition-opacity disabled:opacity-50"
          >
            {cancelLabel}
          </button>
          <button
            type="button"
            onClick={onConfirmar}
            disabled={isDeleting}
            className="m3-dialog-confirm h-[40px] px-2 bg-transparent text-[#F2B8B5] text-[15px] font-medium flex items-center justify-center cursor-pointer active:opacity-70 transition-opacity disabled:opacity-50"
          >
            {isDeleting ? loadingLabel : confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
};
