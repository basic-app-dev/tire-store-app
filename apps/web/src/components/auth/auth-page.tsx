'use client';

import { forwardRef, useEffect, useState, type InputHTMLAttributes } from 'react';
import Image from 'next/image';
import Link from 'next/link';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { loginSchema, signupSchema, type LoginValues, type SignupValues } from './auth-schema';
import styles from './auth.module.css';

type Mode = 'login' | 'signup';
type FieldProps = InputHTMLAttributes<HTMLInputElement> & { label: string; error?: string };
// Form registration supplies a ref, so forward it to the native input.
const Field = forwardRef<HTMLInputElement, FieldProps>(function Field({ label, error, id, ...props }, ref) {
  return <div className={styles.field}>
    <label htmlFor={id}>{label}</label>
    <input {...props} ref={ref} id={id} aria-invalid={Boolean(error)} aria-describedby={error ? `${id}-error` : undefined} />
    {error && <span id={`${id}-error`} className={styles.error}>{error}</span>}
  </div>;
});

function LoginForm({ notify }: { notify: (message: string) => void }) {
  const { register, handleSubmit, formState: { errors } } = useForm<LoginValues>({ resolver: zodResolver(loginSchema) });
  return <form noValidate onSubmit={handleSubmit(() => notify('Demo only. Authentication is not connected.'))}>
    <Field id="username" label="Username" placeholder="Enter Username" autoComplete="username" {...register('username')} error={errors.username?.message} />
    <Field id="login-password" label="Password" placeholder="Enter Password" type="password" autoComplete="current-password" {...register('password')} error={errors.password?.message} />
    <div className={styles.forgot}><button type="button" onClick={() => notify('Password recovery is not connected.')}>Forgot password?</button></div>
    <button type="submit" className={styles.primary}>Sign in</button>
  </form>;
}

function SignupForm({ notify }: { notify: (message: string) => void }) {
  const { register, handleSubmit, formState: { errors, isValid } } = useForm<SignupValues>({
    resolver: zodResolver(signupSchema), mode: 'onChange',
    defaultValues: { name: '', phone: '', email: '', password: '', confirmPassword: '' },
  });
  return <form noValidate onSubmit={handleSubmit(() => notify('Demo only. Account creation is not connected.'))}>
    <Field id="name" label="Name" placeholder="Your full name" autoComplete="name" {...register('name')} error={errors.name?.message} />
    <Field id="phone" label="Phone" placeholder="(XXX) XXX-XXXX" type="tel" autoComplete="tel-national" {...register('phone')} error={errors.phone?.message} />
    <Field id="email" label="Email" placeholder="Email" type="email" autoComplete="email" {...register('email')} error={errors.email?.message} />
    <Field id="signup-password" label="Password" placeholder="Create Password" type="password" autoComplete="new-password" {...register('password')} error={errors.password?.message} />
    <Field id="confirm-password" label="Re-enter Password" placeholder="Re-enter Password" type="password" autoComplete="new-password" {...register('confirmPassword')} error={errors.confirmPassword?.message} />
    <button type="submit" className={styles.primary} disabled={!isValid}>Sign up</button>
  </form>;
}

export function AuthPage({ mode }: { mode: Mode }) {
  const [dark, setDark] = useState(false);
  const [message, setMessage] = useState('');
  const signup = mode === 'signup';
  useEffect(() => { setDark(localStorage.getItem('tire-auth-theme') === 'dark'); }, []);
  function toggleTheme() {
    const next = !dark;
    setDark(next);
    localStorage.setItem('tire-auth-theme', next ? 'dark' : 'light');
  }
  return <div className={`${styles.screen} ${dark ? styles.dark : ''} ${signup ? styles.signup : ''}`}>
    <button type="button" className={styles.theme} onClick={toggleTheme} aria-pressed={dark}>{dark ? 'Light mode' : 'Dark mode'}</button>
    <section className={styles.card} aria-labelledby="auth-title">
      <Image className={styles.logo} src="/images/e3-reference-logo.png" width={80} height={70} alt="E3 Company" priority />
      <h1 id="auth-title">{signup ? 'Create your account' : 'Log in to your account'}</h1>
      <p className={styles.subtitle}>{signup ? 'Welcome! Please enter your details to create an account.' : 'Welcome back! Please enter your details.'}</p>
      <nav className={styles.tabs} aria-label="Account access">
        <Link href="/signup" aria-current={signup ? 'page' : undefined} className={signup ? styles.active : ''}>Sign up</Link>
        <Link href="/login" aria-current={!signup ? 'page' : undefined} className={!signup ? styles.active : ''}>Log in</Link>
      </nav>
      {signup ? <SignupForm notify={setMessage} /> : <LoginForm notify={setMessage} />}
      <button type="button" className={styles.sso} onClick={() => setMessage('SSO is not connected.')}>Continue with SSO</button>
      {message && <p role="status" className={styles.status}>{message}</p>}
      <p className={styles.switchText}>{signup ? 'Already have an account? ' : "Don't have an account? "}<Link href={signup ? '/login' : '/signup'}>{signup ? 'Log in' : 'Sign up'}</Link></p>
      <p className={styles.note}>Offline UI export adapted from E3 Login.js and Signup.js. Use dummy values only. No accounts are created, no email is sent, and no credentials are transmitted or saved. Authentication, MFA and email verification require the original application.</p>
    </section>
  </div>;
}
