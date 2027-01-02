import React, { useState, useRef } from 'react';

interface RippleWave {
  id: number;
  x: number;
  y: number;
  size: number;
}

interface M3RippleButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  children: React.ReactNode;
}

/**
 * Botón con efecto ripple estilo Material 3 al tocar, sin estado seleccionado permanente.
 */
export const M3RippleButton: React.FC<M3RippleButtonProps> = ({
  children,
  className = '',
  onPointerDown,
  onClick,
  disabled,
  type = 'button',
  ...rest
}) => {
  const [ripples, setRipples] = useState<RippleWave[]>([]);
  const nextIdRef = useRef(0);

  const spawnRipple = (e: React.PointerEvent<HTMLButtonElement>) => {
    if (disabled) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const size = Math.max(rect.width, rect.height) * 2;
    const x = e.clientX - rect.left - size / 2;
    const y = e.clientY - rect.top - size / 2;
    const id = nextIdRef.current++;
    setRipples((prev) => [...prev, { id, x, y, size }]);
  };

  return (
    <button
      {...rest}
      type={type}
      disabled={disabled}
      onPointerDown={(e) => {
        spawnRipple(e);
        onPointerDown?.(e);
      }}
      onClick={onClick}
      className={`relative overflow-hidden select-none focus:outline-none ${className}`}
    >
      {ripples.map((r) => (
        <span
          key={r.id}
          onAnimationEnd={() =>
            setRipples((prev) => prev.filter((item) => item.id !== r.id))
          }
          style={{
            left: r.x,
            top: r.y,
            width: r.size,
            height: r.size,
          }}
          className="m3-ripple-wave pointer-events-none absolute rounded-full"
        />
      ))}
      {children}
    </button>
  );
};
