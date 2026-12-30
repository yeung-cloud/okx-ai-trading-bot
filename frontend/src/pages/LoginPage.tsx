import { ArrowLeft, Check, KeyRound, Mail, ShieldCheck } from 'lucide-react';
import { motion, useReducedMotion } from 'motion/react';
import { FormEvent, useEffect, useState } from 'react';
import { useLogin, useNotify } from 'react-admin';
import { useLocation, useNavigate } from 'react-router-dom';
import {
  fetchRegistrationConfig,
  registerAccount,
  resetPasswordByEmail,
  sendEmailVerificationCode,
  type RegistrationConfig,
} from '../api/authProvider';
import { BrandMark } from '../components/BrandMark';
import { LanguageSwitch } from '../components/LanguageSwitch';
import { ThemeToggle } from '../components/ThemeToggle';
import { Button } from '../components/ui/button';
import { Field, Input } from '../components/ui/field';
import { t, useLanguage } from '../i18n';
import { cn } from '../lib/cn';

type AuthMode = 'login' | 'register' | 'forgot';

type LoginPageProps = {
  initialMode?: AuthMode;
  onBackHome?: () => void;
  onAuthSuccess?: () => void;
};

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function LoginPage({ initialMode, onBackHome, onAuthSuccess }: LoginPageProps = {}) {
  useLanguage();
  const reduce = useReducedMotion();
  const login = useLogin();
  const notify = useNotify();
  const navigate = useNavigate();
  const location = useLocation();
  const rawQueryMode = new URLSearchParams(location.search).get('mode');
  const queryMode: AuthMode = rawQueryMode === 'register' ? 'register' : rawQueryMode === 'forgot' ? 'forgot' : 'login';
  const [mode, setMode] = useState<AuthMode>(initialMode ?? queryMode);
  const [regConfig, setRegConfig] = useState<RegistrationConfig>({
    registrationEnabled: true,
    inviteCodeRequired: false,
  });
  const [submitting, setSubmitting] = useState(false);
  const [sendingCode, setSendingCode] = useState(false);
  const [cooldown, setCooldown] = useState(0);
  const [devCodeHint, setDevCodeHint] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [form, setForm] = useState({
    username: '',
    email: '',
    emailCode: '',
    password: '',
    confirmPassword: '',
    inviteCode: '',
  });
  const [touched, setTouched] = useState({
    username: false,
    email: false,
    emailCode: false,
    password: false,
    confirmPassword: false,
    inviteCode: false,
  });
  const [errorMessage, setErrorMessage] = useState('');

  useEffect(() => {
    if (initialMode) {
      setMode(initialMode);
    }
  }, [initialMode]);

  useEffect(() => {
    if (cooldown <= 0) return;
    const timer = window.setInterval(() => {
      setCooldown((prev) => (prev <= 1 ? 0 : prev - 1));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [cooldown]);

  useEffect(() => {
    let active = true;
    void fetchRegistrationConfig().then((config) => {
      if (!active) return;
      setRegConfig(config);
      if (!config.registrationEnabled && mode === 'register') {
        setMode('login');
      }
    });
    return () => {
      active = false;
    };
  }, [mode]);

  const isRegister = mode === 'register' && regConfig.registrationEnabled;
  const isForgot = mode === 'forgot';

  const usernameError = !isForgot && touched.username && !form.username.trim() ? t('请输入账号') : '';
  const emailError = (isRegister || isForgot) && touched.email && !EMAIL_RE.test(form.email.trim())
    ? t('请输入有效的邮箱地址')
    : '';
  const emailCodeError = (isRegister || isForgot) && touched.emailCode && !form.emailCode.trim()
    ? t('请输入邮箱验证码')
    : '';
  const passwordError = touched.password && !form.password
    ? t('请输入密码')
    : (isRegister || isForgot) && touched.password && form.password.length < 6
      ? t('密码长度不能少于 6 位')
      : '';
  const confirmPasswordError = (isRegister || isForgot) && touched.confirmPassword && form.confirmPassword !== form.password
    ? t('两次输入的密码不一致')
    : '';
  const inviteCodeError = isRegister && regConfig.inviteCodeRequired && touched.inviteCode && !form.inviteCode.trim()
    ? t('请输入邀请码')
    : '';

  function switchMode(nextMode: AuthMode) {
    setMode(nextMode);
    setErrorMessage('');
    setDevCodeHint('');
    setCooldown(0);
    setTouched({
      username: false,
      email: false,
      emailCode: false,
      password: false,
      confirmPassword: false,
      inviteCode: false,
    });
    setForm((current) => ({
      ...current,
      emailCode: '',
      password: '',
      confirmPassword: '',
    }));
  }

  async function handleSendCode() {
    const email = form.email.trim();
    setTouched((current) => ({ ...current, email: true }));
    if (!EMAIL_RE.test(email)) {
      setErrorMessage('请输入有效的邮箱地址');
      return;
    }
    setSendingCode(true);
    setErrorMessage('');
    setDevCodeHint('');
    try {
      const result = await sendEmailVerificationCode(email, isForgot ? 'RESET_PASSWORD' : 'REGISTER');
      setCooldown(Math.max(1, Math.round(result.cooldownSeconds || 60)));
      if (result.devCode) {
        setDevCodeHint(result.devCode);
      }
      notify(t(result.message || '验证码已发送，请查收邮箱'), { type: 'success' });
    } catch (error) {
      const message = error instanceof Error ? error.message : '发送验证码失败';
      setErrorMessage(message);
      notify(message, { type: 'error' });
    } finally {
      setSendingCode(false);
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setTouched({
      username: true,
      email: true,
      emailCode: true,
      password: true,
      confirmPassword: true,
      inviteCode: true,
    });

    if (isForgot) {
      const email = form.email.trim();
      if (!EMAIL_RE.test(email)) {
        setErrorMessage('请输入有效的邮箱地址');
        return;
      }
      if (!form.emailCode.trim()) {
        setErrorMessage('请输入邮箱验证码');
        return;
      }
      if (form.password.length < 6) {
        setErrorMessage('密码长度不能少于 6 位');
        return;
      }
      if (form.confirmPassword !== form.password) {
        setErrorMessage('两次输入的密码不一致');
        return;
      }
      setSubmitting(true);
      setErrorMessage('');
      try {
        await resetPasswordByEmail({
          email,
          emailCode: form.emailCode.trim(),
          newPassword: form.password,
        });
        notify(t('密码已重置，请使用新密码登录'), { type: 'success' });
        switchMode('login');
      } catch (error) {
        const message = error instanceof Error ? error.message : '重置密码失败';
        setErrorMessage(message);
        notify(message, { type: 'error' });
      } finally {
        setSubmitting(false);
      }
      return;
    }

    const username = form.username.trim();
    if (!username || !form.password) {
      setErrorMessage(!username ? '请输入账号' : '请输入密码');
      return;
    }
    if (isRegister) {
      if (!EMAIL_RE.test(form.email.trim())) {
        setErrorMessage('请输入有效的邮箱地址');
        return;
      }
      if (!form.emailCode.trim()) {
        setErrorMessage('请输入邮箱验证码');
        return;
      }
      if (form.password.length < 6) {
        setErrorMessage('密码长度不能少于 6 位');
        return;
      }
      if (form.confirmPassword !== form.password) {
        setErrorMessage('两次输入的密码不一致');
        return;
      }
      if (regConfig.inviteCodeRequired && !form.inviteCode.trim()) {
        setErrorMessage('请输入邀请码');
        return;
      }
    }
    setSubmitting(true);
    setErrorMessage('');
    try {
      if (isRegister) {
        await registerAccount({
          username,
          email: form.email.trim(),
          emailCode: form.emailCode.trim(),
          password: form.password,
          inviteCode: form.inviteCode.trim(),
        });
        notify(t('注册成功，请绑定 OKX 密钥并配置大模型 API'), { type: 'success' });
        if (onAuthSuccess) onAuthSuccess();
        else navigate('/', { replace: true });
      } else {
        await login({ username, password: form.password });
        if (onAuthSuccess) onAuthSuccess();
      }
    } catch (error) {
      const fallback = isRegister ? '注册失败' : '账号或密码错误';
      const message = error instanceof Error ? error.message : fallback;
      setErrorMessage(message || fallback);
      setForm((current) => ({ ...current, password: '', confirmPassword: '' }));
      notify(message || t(fallback), { type: 'error' });
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="flex min-h-dvh flex-col bg-canvas px-4 py-5 text-ink sm:px-8 lg:px-14">
      <div className="mx-auto flex w-full max-w-[1220px] items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          {onBackHome ? (
            <button
              type="button"
              onClick={onBackHome}
              className="inline-flex items-center gap-1.5 rounded-lg border border-line-strong bg-raised px-3.5 py-1.5 text-[13px] font-medium text-ink transition-colors hover:bg-sunken"
            >
              <ArrowLeft size={14} />
              {t('返回首页')}
            </button>
          ) : (
            <div className="flex items-center gap-2.5">
              <BrandMark tone="forest" size={26} />
              <b className="text-[16px] font-semibold tracking-[-0.02em]">Vektor</b>
            </div>
          )}
        </div>
        <div className="flex items-center gap-2">
          <ThemeToggle />
          <LanguageSwitch />
        </div>
      </div>

      <div className="mx-auto flex w-full max-w-[1220px] flex-1 items-center py-6 sm:py-8">
        <motion.div
          className="grid w-full items-center gap-8 lg:grid-cols-[440px_minmax(0,1fr)] lg:gap-12"
          initial={reduce ? false : { opacity: 0, y: 10 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.25, ease: [0.22, 1, 0.36, 1] }}
        >
          <div className="rounded-2xl border border-line-strong bg-raised p-6 shadow-[0_16px_48px_rgba(0,0,0,0.22)] sm:p-8">
            <div className="mb-5 flex items-center gap-2.5">
              <BrandMark tone="forest" size={26} />
              <b className="text-[16px] font-semibold tracking-[-0.02em]">Vektor</b>
              <span className="rounded border border-accent/30 bg-accent-soft px-1.5 py-0.5 font-mono text-[10px] font-semibold uppercase tracking-wider text-accent-ink">
                TERMINAL
              </span>
            </div>

            {isForgot ? (
              <button
                type="button"
                onClick={() => switchMode('login')}
                className="mb-5 inline-flex items-center gap-1.5 rounded-lg bg-sunken px-3 py-1.5 text-[12px] font-medium text-muted transition-colors hover:text-ink"
              >
                <ArrowLeft size={13} />
                {t('返回登录')}
              </button>
            ) : regConfig.registrationEnabled ? (
              <div className="mb-5 inline-flex rounded-lg border border-line bg-sunken p-1" role="tablist" aria-label={t('账号入口')}>
                {(['login', 'register'] as const).map((tab) => (
                  <button
                    key={tab}
                    type="button"
                    role="tab"
                    aria-selected={mode === tab}
                    className={cn(
                      'h-8 min-w-20 rounded-md px-4 text-[13px] font-medium transition-colors',
                      mode === tab
                        ? 'bg-raised text-ink shadow-sm'
                        : 'text-muted hover:text-ink',
                    )}
                    onClick={() => switchMode(tab)}
                  >
                    {tab === 'login' ? t('登录') : t('注册')}
                  </button>
                ))}
              </div>
            ) : null}

            <h1 className="text-[26px] font-semibold leading-[32px] tracking-[-0.02em] sm:text-[30px]">
              {isForgot ? t('找回密码') : isRegister ? t('创建账号') : t('欢迎回来')}
            </h1>
            <p className="mt-2 text-[14px] leading-6 text-muted">
              {isForgot
                ? t('通过注册邮箱获取 6 位验证码，校验通过后即可重置登录密码。')
                : isRegister
                  ? t('填写用户名与邮箱并完成验证码校验，注册后可绑定自己的 OKX 密钥与大模型 API。')
                  : t('使用已创建的系统账号进入控制台。')}
            </p>

            <form className="mt-6" onSubmit={(event) => void submit(event)} noValidate>
              {errorMessage ? <p className="mb-4 rounded-xl bg-down/10 px-3 py-2 text-[13px] leading-5 text-down" role="alert">{t(errorMessage)}</p> : null}

              {devCodeHint ? (
                <div className="mb-4 rounded-xl border border-accent/30 bg-accent-soft px-3.5 py-2.5 text-[12px] leading-5 text-ink">
                  <span className="font-semibold">{t('本地开发邮件验证码')}：</span>
                  <code className="ml-1 rounded bg-raised px-1.5 py-0.5 font-mono text-[13px] font-semibold tracking-widest">
                    {devCodeHint}
                  </code>
                  <button
                    type="button"
                    onClick={() => setForm((current) => ({ ...current, emailCode: devCodeHint }))}
                    className="ml-2 underline hover:opacity-80"
                  >
                    {t('填入')}
                  </button>
                </div>
              ) : null}

              {!isForgot ? (
                <Field label={t('用户名')} error={usernameError} hint={isRegister ? t('3-32 位字母、数字、点、下划线或短横线') : undefined}>
                  <Input
                    required
                    name="username"
                    autoComplete="username"
                    autoFocus={!isForgot}
                    value={form.username}
                    disabled={submitting}
                    aria-invalid={Boolean(usernameError)}
                    onBlur={() => setTouched((current) => ({ ...current, username: true }))}
                    onChange={(event) => setForm((current) => ({ ...current, username: event.target.value }))}
                  />
                </Field>
              ) : null}

              {isRegister || isForgot ? (
                <>
                  <Field className={isForgot ? '' : 'mt-4'} label={t('邮箱')} error={emailError}>
                    <div className="flex gap-2">
                      <Input
                        required
                        type="email"
                        name="email"
                        autoComplete="email"
                        autoFocus={isForgot}
                        placeholder="you@example.com"
                        value={form.email}
                        disabled={submitting || sendingCode}
                        aria-invalid={Boolean(emailError)}
                        onBlur={() => setTouched((current) => ({ ...current, email: true }))}
                        onChange={(event) => setForm((current) => ({ ...current, email: event.target.value }))}
                      />
                      <Button
                        type="button"
                        variant="ghost"
                        size="md"
                        className="shrink-0 px-3.5 text-[12px]"
                        disabled={sendingCode || cooldown > 0 || submitting}
                        onClick={() => void handleSendCode()}
                      >
                        <Mail size={13} />
                        {sendingCode
                          ? t('发送中...')
                          : cooldown > 0
                            ? `${cooldown}s`
                            : t('发送验证码')}
                      </Button>
                    </div>
                  </Field>

                  <Field className="mt-4" label={t('邮箱验证码')} error={emailCodeError}>
                    <Input
                      required
                      name="emailCode"
                      inputMode="numeric"
                      autoComplete="one-time-code"
                      maxLength={8}
                      placeholder={t('请输入 6 位邮箱验证码')}
                      value={form.emailCode}
                      disabled={submitting}
                      aria-invalid={Boolean(emailCodeError)}
                      className="font-mono tracking-[0.2em]"
                      onBlur={() => setTouched((current) => ({ ...current, emailCode: true }))}
                      onChange={(event) => setForm((current) => ({ ...current, emailCode: event.target.value }))}
                    />
                  </Field>
                </>
              ) : null}

              <Field className="mt-4" label={isForgot ? t('新密码') : t('密码')} error={passwordError}>
                <div className="relative">
                  <Input
                    required
                    name="password"
                    type={showPassword ? 'text' : 'password'}
                    autoComplete={isRegister || isForgot ? 'new-password' : 'current-password'}
                    value={form.password}
                    disabled={submitting}
                    aria-invalid={Boolean(passwordError)}
                    className="pr-16"
                    onBlur={() => setTouched((current) => ({ ...current, password: true }))}
                    onChange={(event) => setForm((current) => ({ ...current, password: event.target.value }))}
                  />
                  <button
                    type="button"
                    className="absolute right-3 top-1/2 -translate-y-1/2 text-[13px] font-medium text-muted"
                    aria-label={showPassword ? t('隐藏密码') : t('显示密码')}
                    onClick={() => setShowPassword((value) => !value)}
                  >
                    {showPassword ? t('隐藏') : t('显示')}
                  </button>
                </div>
              </Field>

              {!isRegister && !isForgot ? (
                <div className="mt-2 flex justify-end">
                  <button
                    type="button"
                    onClick={() => switchMode('forgot')}
                    className="inline-flex items-center gap-1 text-[12px] font-medium text-muted transition-colors hover:text-ink"
                  >
                    <KeyRound size={12} />
                    {t('忘记密码？')}
                  </button>
                </div>
              ) : null}

              {isRegister || isForgot ? (
                <Field className="mt-4" label={isForgot ? t('确认新密码') : t('确认密码')} error={confirmPasswordError}>
                  <Input
                    required
                    name="confirmPassword"
                    type={showPassword ? 'text' : 'password'}
                    autoComplete="new-password"
                    value={form.confirmPassword}
                    disabled={submitting}
                    aria-invalid={Boolean(confirmPasswordError)}
                    onBlur={() => setTouched((current) => ({ ...current, confirmPassword: true }))}
                    onChange={(event) => setForm((current) => ({ ...current, confirmPassword: event.target.value }))}
                  />
                </Field>
              ) : null}

              {isRegister && regConfig.inviteCodeRequired ? (
                <Field className="mt-4" label={t('邀请码')} error={inviteCodeError}>
                  <Input
                    required
                    name="inviteCode"
                    autoComplete="off"
                    value={form.inviteCode}
                    disabled={submitting}
                    aria-invalid={Boolean(inviteCodeError)}
                    onBlur={() => setTouched((current) => ({ ...current, inviteCode: true }))}
                    onChange={(event) => setForm((current) => ({ ...current, inviteCode: event.target.value }))}
                  />
                </Field>
              ) : null}

              <Button className="mt-6 w-full" variant="primary" size="md" type="submit" disabled={submitting}>
                {submitting
                  ? (isForgot ? t('重置中...') : isRegister ? t('注册中...') : t('登录中...'))
                  : (isForgot ? t('校验并重置密码') : isRegister ? t('注册并进入控制台') : t('登录'))}
              </Button>
            </form>
            <p className="mt-4 text-[12px] leading-5 text-muted">
              {isForgot
                ? t('验证码 10 分钟内有效且仅可使用一次。重置后所有旧密码立即失效。')
                : isRegister
                  ? t('新注册账号默认为普通用户，邮箱用于安全找回密码，密钥按账号严格隔离。')
                  : t('凭据经安全哈希保存。忘记密码可通过绑定邮箱验证码自助找回。')}
            </p>
          </div>

          {/* Right Dark Trading Terminal Showcase Panel */}
          <div className="relative hidden overflow-hidden rounded-2xl border border-[#252C37] bg-[#12161C] p-9 text-[#EAECEF] lg:flex lg:min-h-[520px] lg:flex-col lg:justify-between">
            <div
              className="pointer-events-none absolute inset-0"
              style={{
                background:
                  'radial-gradient(65% 65% at 80% 18%, rgba(47, 129, 247, 0.2) 0%, rgba(18, 22, 28, 0.94) 60%, rgba(11, 14, 17, 1) 100%)',
              }}
            />
            <div className="terminal-grid-bg pointer-events-none absolute inset-0 opacity-60" />

            <div className="relative z-10">
              <span className="inline-flex items-center gap-2 rounded-md border border-[#0ECB81]/25 bg-[#0ECB81]/10 px-2.5 py-1 text-[12px] font-medium text-[#0ECB81]">
                <span className="size-1.5 rounded-full bg-[#0ECB81]" />
                {t('账户与风控优先于下单')}
              </span>
              <h2 className="mt-5 text-[36px] font-semibold leading-[1.18] tracking-[-0.025em] text-white">
                {t('把纪律交给系统，')}<br />{t('把判断留给自己。')}
              </h2>
              <p className="mt-4 max-w-[430px] text-[14px] leading-[1.7] text-[#848E9C]">
                {t('确认订单之前，先核对权益、可用余额和风控状态。OKX 密钥与个人大模型 API 均按用户 AES-GCM 加密隔离。')}
              </p>
            </div>

            <div className="relative z-10 mt-8 grid gap-3 sm:grid-cols-2">
              <div className="rounded-xl border border-white/[0.08] bg-[#0B0E11]/90 p-4 text-[#EAECEF]">
                <div className="flex items-center gap-2 text-[12px] font-semibold text-white">
                  <span className="grid size-6 place-items-center rounded-md bg-[#0ECB81]/14 text-[#0ECB81]">
                    <ShieldCheck size={13} />
                  </span>
                  OKX API · AES-GCM
                </div>
                <p className="mt-2 text-[12px] leading-5 text-[#848E9C]">
                  {t('支持 DEMO 模拟盘与 LIVE 实盘，密钥永不回显明文。')}
                </p>
              </div>
              <div className="rounded-xl border border-[#2F81F7]/30 bg-[#2F81F7]/10 p-4 text-[#EAECEF]">
                <div className="flex items-center gap-2 text-[12px] font-semibold text-[#58A6FF]">
                  <span className="grid size-6 place-items-center rounded-md bg-[#2F81F7]/20 text-[#58A6FF]">
                    <Check size={13} strokeWidth={2.5} />
                  </span>
                  LLM API · BYOK
                </div>
                <p className="mt-2 text-[12px] leading-5 text-[#A9B4C2]">
                  {t('自带 DeepSeek / OpenAI / Moonshot API Key，一键测试连通性。')}
                </p>
              </div>
            </div>
          </div>
        </motion.div>
      </div>
    </div>
  );
}
