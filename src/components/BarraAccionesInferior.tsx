import React from 'react';
import { MaterialSymbolRounded } from './MaterialSymbolRounded';
import { M3RippleButton } from './M3RippleButton';

export interface BarraAccionesProps {
  onCompartir: () => void;
  onCopiar: () => void;
  onEliminar: () => void;
  onMas: () => void;
  menuMasAbierto?: boolean;
  esInmersivo?: boolean;
}

export const BarraAccionesInferior: React.FC<BarraAccionesProps> = ({
  onCompartir,
  onCopiar,
  onEliminar,
  onMas,
  esInmersivo = false,
}) => {
  return (
    <footer
      onClick={(e) => e.stopPropagation()}
      style={{
        backgroundColor: '#1D1B20',
        paddingBottom: 'var(--safe-bottom, env(safe-area-inset-bottom, 0px))',
      }}
      className={`m3-viewer-bottom-bar fixed bottom-0 left-0 right-0 z-50 w-full bg-[#1D1B20] border-0 shadow-none transition-all duration-300 select-none font-[Roboto,system-ui,-apple-system,sans-serif] ${
        esInmersivo ? 'translate-y-full opacity-0 pointer-events-none' : 'translate-y-0 opacity-100'
      }`}
    >
      <div className="grid grid-cols-4 h-[80px] w-full">
        {/* 1. Compartir */}
        <M3RippleButton
          onClick={onCompartir}
          className="m3-viewer-bottom-btn h-full w-full flex flex-col items-center justify-center gap-1 bg-transparent text-[#E6E0E9] cursor-pointer"
          aria-label="Compartir"
        >
          <MaterialSymbolRounded name="share" size={24} className="text-[#E6E0E9]" />
          <span className="text-[12px] font-medium leading-[16px] tracking-[0.04em] text-[#E6E0E9]">
            Compartir
          </span>
        </M3RippleButton>

        {/* 2. Copiar */}
        <M3RippleButton
          onClick={onCopiar}
          className="m3-viewer-bottom-btn h-full w-full flex flex-col items-center justify-center gap-1 bg-transparent text-[#E6E0E9] cursor-pointer"
          aria-label="Copiar"
        >
          <MaterialSymbolRounded name="content_copy" size={24} className="text-[#E6E0E9]" />
          <span className="text-[12px] font-medium leading-[16px] tracking-[0.04em] text-[#E6E0E9]">
            Copiar
          </span>
        </M3RippleButton>

        {/* 3. Eliminar */}
        <M3RippleButton
          onClick={onEliminar}
          className="m3-viewer-bottom-btn h-full w-full flex flex-col items-center justify-center gap-1 bg-transparent text-[#E6E0E9] cursor-pointer"
          aria-label="Eliminar"
        >
          <MaterialSymbolRounded name="delete" size={24} className="text-[#E6E0E9]" />
          <span className="text-[12px] font-medium leading-[16px] tracking-[0.04em] text-[#E6E0E9]">
            Eliminar
          </span>
        </M3RippleButton>

        {/* 4. Más */}
        <M3RippleButton
          onClick={onMas}
          className="m3-viewer-bottom-btn h-full w-full flex flex-col items-center justify-center gap-1 bg-transparent text-[#E6E0E9] cursor-pointer"
          aria-label="Más"
        >
          <MaterialSymbolRounded name="more_vert" size={24} className="text-[#E6E0E9]" />
          <span className="text-[12px] font-medium leading-[16px] tracking-[0.04em] text-[#E6E0E9]">
            Más
          </span>
        </M3RippleButton>
      </div>
    </footer>
  );
};
