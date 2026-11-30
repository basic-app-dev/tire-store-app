'use client';

import { useEffect, useState } from 'react';
import Image from 'next/image';
import Link from 'next/link';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { Moon, Sun } from 'lucide-react';
import { Button, Card, CardContent, FormField, cn } from '@tire-store/ui';
import { loginSchema, signupSchema, type LoginValues, type SignupValues } from './auth-schema';

type Mode = 'login' | 'signup';

function LoginForm({ notify }: { notify: (message: string) => void }) {
  const {
    register,
    handleSubmit,
    formState: { errors },
  } = useForm<LoginValues>({ resolver: zodResolver(loginSchema) });

  return (
    <form
      noValidate
      className="space-y-4"
      onSubmit={handleSubmit(() =>
        notify('Demo mode: CarZoneAuto authentication is not connected to Keycloak yet.')
      )}
    >
      <FormField
        id="username"
        label="Username or Email"
        placeholder="Enter your username"
        autoComplete="username"
        {...register('username')}
        error={errors.username?.message}
      />
      <FormField
        id="login-password"
        label="Password"
        placeholder="Enter your password"
        type="password"
        autoComplete="current-password"
        {...register('password')}
        error={errors.password?.message}
      />
      <div className="flex justify-end">
        <button
          type="button"
          className="text-xs font-semibold text-brand hover:underline dark:text-maroon-300"
          onClick={() => notify('Password recovery will connect to CarZoneAuto SSO.')}
        >
          Forgot password?
        </button>
      </div>
      <Button type="submit" className="w-full h-11 text-sm font-semibold">
        Sign in to CarZoneAuto
      </Button>
    </form>
  );
}

function SignupForm({ notify }: { notify: (message: string) => void }) {
  const {
    register,
    handleSubmit,
    formState: { errors, isValid },
  } = useForm<SignupValues>({
    resolver: zodResolver(signupSchema),
    mode: 'onChange',
    defaultValues: { name: '', phone: '', email: '', password: '', confirmPassword: '' },
  });

  return (
    <form
      noValidate
      className="space-y-3.5"
      onSubmit={handleSubmit(() =>
        notify('Demo mode: CarZoneAuto account registration is not connected yet.')
      )}
    >
      <FormField
        id="name"
        label="Full Name"
        placeholder="Your full name"
        autoComplete="name"
        {...register('name')}
        error={errors.name?.message}
      />
      <FormField
        id="phone"
        label="Phone Number"
        placeholder="(XXX) XXX-XXXX"
        type="tel"
        autoComplete="tel-national"
        {...register('phone')}
        error={errors.phone?.message}
      />
      <FormField
        id="email"
        label="Email Address"
        placeholder="you@example.com"
        type="email"
        autoComplete="email"
        {...register('email')}
        error={errors.email?.message}
      />
      <FormField
        id="signup-password"
        label="Password"
        placeholder="Create a password"
        type="password"
        autoComplete="new-password"
        {...register('password')}
        error={errors.password?.message}
      />
      <FormField
        id="confirm-password"
        label="Confirm Password"
        placeholder="Re-enter your password"
        type="password"
        autoComplete="new-password"
        {...register('confirmPassword')}
        error={errors.confirmPassword?.message}
      />
      <Button type="submit" className="w-full h-11 text-sm font-semibold" disabled={!isValid}>
        Create CarZoneAuto Account
      </Button>
    </form>
  );
}

export function AuthPage({ mode }: { mode: Mode }) {
  const [dark, setDark] = useState(false);
  const [message, setMessage] = useState('');
  const signup = mode === 'signup';

  useEffect(() => {
    setDark(localStorage.getItem('carzoneauto-auth-theme') === 'dark');
  }, []);

  function toggleTheme() {
    const next = !dark;
    setDark(next);
    localStorage.setItem('carzoneauto-auth-theme', next ? 'dark' : 'light');
  }

  return (
    <div
      className={cn(
        dark && 'dark',
        'relative flex min-h-[calc(100vh-5rem)] items-center justify-center px-4 py-12 transition-colors',
        dark ? 'bg-obsidian-950 text-white' : 'bg-obsidian-100 text-obsidian-950'
      )}
    >
      <Button
        type="button"
        variant="outline"
        size="sm"
        onClick={toggleTheme}
        aria-pressed={dark}
        className="absolute right-4 top-4 gap-1.5"
      >
        {dark ? <Sun className="h-3.5 w-3.5" /> : <Moon className="h-3.5 w-3.5" />}
        {dark ? 'Light' : 'Dark'}
      </Button>

      <Card className="w-full max-w-md border-obsidian-200 bg-white shadow-bay dark:border-obsidian-800 dark:bg-obsidian-900">
        <CardContent className="p-7 sm:p-8">
          <div className="mb-6 flex flex-col items-center text-center">
            <Link href="/" className="mb-3 inline-flex items-center gap-2.5">
              <Image
                src="/images/carzoneauto-logo.png"
                width={96}
                height={42}
                alt="CarZoneAuto"
                priority
                className="h-10 w-auto object-contain dark:rounded-md dark:bg-white dark:px-2 dark:py-1"
              />
            </Link>
            <p className="text-xs font-bold uppercase tracking-[0.2em] text-brand dark:text-maroon-300">
              CarZoneAuto
            </p>
            <h1 id="auth-title" className="mt-1 text-2xl font-bold tracking-tight text-obsidian-950 dark:text-white">
              {signup ? 'Create your account' : 'Welcome back'}
            </h1>
            <p className="mt-1.5 text-sm text-obsidian-600 dark:text-obsidian-300">
              {signup
                ? 'Sign up to manage your vehicles, tires, and service appointments.'
                : 'Sign in to access your CarZoneAuto garage and orders.'}
            </p>
          </div>

          <nav
            aria-label="Account access"
            className="mb-6 grid grid-cols-2 rounded-lg border border-obsidian-200 bg-obsidian-100 p-1 dark:border-obsidian-800 dark:bg-obsidian-950"
          >
            <Link
              href="/login"
              aria-current={!signup ? 'page' : undefined}
              className={cn(
                'rounded-md py-2 text-center text-sm font-semibold transition-colors',
                !signup
                  ? 'bg-obsidian-950 text-white shadow-sm dark:bg-brand'
                  : 'text-obsidian-600 hover:text-obsidian-950 dark:text-obsidian-400 dark:hover:text-white'
              )}
            >
              Log in
            </Link>
            <Link
              href="/signup"
              aria-current={signup ? 'page' : undefined}
              className={cn(
                'rounded-md py-2 text-center text-sm font-semibold transition-colors',
                signup
                  ? 'bg-obsidian-950 text-white shadow-sm dark:bg-brand'
                  : 'text-obsidian-600 hover:text-obsidian-950 dark:text-obsidian-400 dark:hover:text-white'
              )}
            >
              Sign up
            </Link>
          </nav>

          {signup ? <SignupForm notify={setMessage} /> : <LoginForm notify={setMessage} />}

          <div className="my-4 flex items-center gap-3">
            <div className="h-px flex-1 bg-obsidian-200 dark:bg-obsidian-800" />
            <span className="text-xs font-medium uppercase tracking-wider text-obsidian-400">or</span>
            <div className="h-px flex-1 bg-obsidian-200 dark:bg-obsidian-800" />
          </div>

          <Button
            type="button"
            variant="outline"
            className="w-full h-11"
            onClick={() => setMessage('SSO via Keycloak is not connected in demo mode.')}
          >
            Continue with CarZoneAuto SSO
          </Button>

          {message ? (
            <p
              role="status"
              className="mt-4 rounded-lg border border-maroon-200 bg-maroon-50 px-3 py-2 text-xs font-medium text-maroon-800 dark:border-maroon-800 dark:bg-maroon-950/60 dark:text-maroon-200"
            >
              {message}
            </p>
          ) : null}

          <p className="mt-5 text-center text-sm text-obsidian-600 dark:text-obsidian-300">
            {signup ? 'Already have an account? ' : "Don't have an account? "}
            <Link
              href={signup ? '/login' : '/signup'}
              className="font-semibold text-brand hover:underline dark:text-maroon-300"
            >
              {signup ? 'Log in' : 'Sign up'}
            </Link>
          </p>

          <p className="mt-5 border-t border-obsidian-200 pt-4 text-center text-xs leading-relaxed text-obsidian-500 dark:border-obsidian-800 dark:text-obsidian-400">
            CarZoneAuto storefront preview. Demo inputs are validated locally and are not transmitted
            or stored.
          </p>
        </CardContent>
      </Card>
    </div>
  );
}
