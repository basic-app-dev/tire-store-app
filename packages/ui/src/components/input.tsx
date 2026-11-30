import * as React from 'react';
import { cn } from '../utils/cn';

export interface InputProps extends React.InputHTMLAttributes<HTMLInputElement> {
  hasError?: boolean;
}

export const Input = React.forwardRef<HTMLInputElement, InputProps>(
  ({ className, hasError, type = 'text', ...props }, ref) => {
    return (
      <input
        type={type}
        ref={ref}
        aria-invalid={hasError || props['aria-invalid']}
        className={cn(
          'flex h-11 w-full rounded-lg border bg-white px-3.5 py-2 text-sm text-obsidian-950 placeholder:text-obsidian-400 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-brand focus-visible:ring-offset-1 disabled:cursor-not-allowed disabled:opacity-50 dark:bg-obsidian-950 dark:text-white dark:placeholder:text-obsidian-500',
          hasError
            ? 'border-maroon-600 focus-visible:ring-maroon-600'
            : 'border-obsidian-300 dark:border-obsidian-700',
          className
        )}
        {...props}
      />
    );
  }
);
Input.displayName = 'Input';
