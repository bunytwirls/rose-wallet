import { useEffect, useRef, useState, type FormEvent, type InputHTMLAttributes } from 'react'
import { createRoot } from 'react-dom/client'
import { api, ApiError, type Challenge, type Entry, type LoanEligibility, type LoanQuote, type LoanStatus,
  type Notice, type Profile, type Receipt } from './api'
import './style.css'

const messages: Record<string, string> = {
  ACCESS_REQUIRED: 'Sign in to continue.', INVALID_PHONE: 'Enter an 11-digit mobile number that starts with 013 to 019.',
  INVALID_PIN: 'Enter a 5- or 6-digit PIN.', INVALID_CREDENTIALS: 'The mobile number or PIN is incorrect.',
  INVALID_CONFIRMATION_PIN: 'The confirmation PIN is incorrect.',
  ENROLLMENT_UNAVAILABLE: 'Account creation is unavailable.',
  OTP_INVALID_OR_EXPIRED: 'The code is incorrect or has expired.', PHONE_ALREADY_REGISTERED: 'This number already has an account or an active code.',
  PIN_LOCKED: 'Too many incorrect PIN attempts. Try again in a moment.',
  RATE_LIMITED: 'Too many requests. Try again in a minute.', WALLET_UNAVAILABLE: 'We couldn’t find an active wallet for that number.',
  DAILY_LIMIT: 'This transfer would exceed your daily limit.', INSUFFICIENT_FUNDS: 'Your wallet does not have enough funds.',
  FAUCET_LIMIT: 'The demo funding limit has been reached.', FAUCET_UNAVAILABLE: 'Demo funding is unavailable.',
  IDEMPOTENCY_RESULT_EXPIRED: 'Check your activity to see whether this transfer went through.',
  INVALID_TRANSFER: 'Enter a recipient other than your own number and a positive amount.',
  INVALID_LOAN_TERMS: 'Enter an amount from CR 1,000 to CR 10,000.',
  LOAN_NOT_ELIGIBLE: 'Your wallet can’t borrow right now.',
  LOAN_PORTFOLIO_LIMIT: 'Demo loan funds have run out.',
  PAYMENT_EXCEEDS_DUE: 'Enter an amount no greater than the balance due.',
  PAYOFF_RECONFIRMATION_REQUIRED: 'The payoff changed. Refresh the loan and confirm the new amount.',
}
const errorText = (error: unknown) => error instanceof ApiError
  ? messages[error.code] ?? 'Couldn’t complete that request. Try again.'
  : 'The connection was interrupted. Try again.'
const formatCredits = (minorUnits: number) => 'CR ' + (minorUnits / 100).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const dateText = (value: string) => new Intl.DateTimeFormat('en-GB', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'Etc/GMT-6',
}).format(new Date(value))
const dayText = (value: string) => new Intl.DateTimeFormat('en-GB', {
  dateStyle: 'medium', timeZone: 'Etc/GMT-6',
}).format(new Date(value))
const clockText = (value: string) => new Intl.DateTimeFormat('en-GB', {
  timeStyle: 'short', timeZone: 'Etc/GMT-6',
}).format(new Date(value))
const amountFrom = (value: string) => {
  if (!/^\d+(\.\d{1,2})?$/.test(value)) return 0
  const [wholeCredits, decimals = ''] = value.split('.')
  const minorUnits = Number(wholeCredits) * 100 + Number(decimals.padEnd(2, '0'))
  return Number.isSafeInteger(minorUnits) ? minorUnits : 0
}

const check = {
  phone: (value: string, empty = 'Enter your wallet ID.') => !value.trim() ? empty
    : /^(?:(?:\+880|0)1[3-9][0-9]{8}|DEMO-[0-9a-f]{32}|RW-[2-9A-HJ-NP-Z]{8})$/i.test(value.trim()) ? '' : 'Enter a valid wallet ID or mobile number.',
  name: (value: string) => value.trim() ? '' : 'Enter your name.',
  pin: (value: string) => !value ? 'Enter your PIN.' : /^[0-9]{5,6}$/.test(value) ? '' : 'Enter a 5- or 6-digit PIN.',
  code: (value: string) => !value.trim() ? 'Enter the verification code.'
    : /^[0-9]{6}$/.test(value.trim()) ? '' : 'Enter the 6-digit code shown above.',
  amount: (value: string, empty = 'Enter an amount.') => !value.trim() ? empty
    : amountFrom(value) ? '' : 'Enter an amount above zero with up to 2 decimal places.',
}

// Errors appear when a form is submitted, then update as the person types.
function useFieldErrors<K extends string>(rules: Record<K, (value: string) => string>, ids: Record<K, string>) {
  const [errors, setErrors] = useState<Partial<Record<K, string>>>({})
  const show = (field: K, message: string, focus = false) => {
    setErrors(previous => ({ ...previous, [field]: message || undefined }))
    if (focus && message) document.getElementById(ids[field])?.focus()
  }
  return {
    errors, show,
    clear: () => setErrors({}),
    change: (field: K, value: string) => { if (errors[field]) show(field, rules[field](value)) },
    validate(values: Partial<Record<K, string>>) {
      const fields = Object.keys(values) as K[]
      const next: Partial<Record<K, string>> = {}
      for (const field of fields) next[field] = rules[field](values[field] ?? '') || undefined
      setErrors(next)
      const first = fields.find(field => next[field])
      if (first) document.getElementById(ids[first])?.focus()
      return !first
    },
  }
}

function FieldError({ id, error }: { id: string; error?: string }) {
  return <div aria-live="polite">{error && <p className="field-error" id={id + '-error'}>{error}</p>}</div>
}

function TextField({ id, label, error, describedBy, onValue, ...input }: {
  id: string; label: string; error?: string; describedBy?: string; onValue: (value: string) => void
} & Omit<InputHTMLAttributes<HTMLInputElement>, 'id' | 'onChange'>) {
  const described = [error ? id + '-error' : '', describedBy ?? ''].filter(Boolean).join(' ')
  return <div className="field">
    <label htmlFor={id}>{label}</label>
    <input id={id} {...input} onChange={event => onValue(event.target.value)}
      aria-invalid={error ? true : undefined} aria-describedby={described || undefined} />
    <FieldError id={id} error={error} />
  </div>
}

function Brand() {
  return <a className="brand" href="#/"><span className="brand-mark" aria-hidden="true">R</span><span>Rose Wallet</span></a>
}

function RoseBloom({ placement, bud = false }: { placement: string; bud?: boolean }) {
  return <span className={'rose-bloom ' + placement} aria-hidden="true">
    {bud && <img className="rose-bud" src="/watercolor-bud.webp" alt="" draggable={false} />}
    <img className="rose-flower" src="/watercolor-rose.webp" alt="" draggable={false} />
  </span>
}

function Homepage({ profile, checking, sessionError, retry, signOut }: {
  profile?: Profile; checking: boolean; sessionError: string; retry: () => void; signOut: () => void
}) {
  return <div className="public-shell">
    <div className="page-garden" aria-hidden="true">
      <RoseBloom placement="garden-left" bud />
      <RoseBloom placement="garden-right" />
    </div>
    <header className="public-header">
      <Brand />
      <div className="public-account">
        {profile ? <>
          <span className="account-status">Signed in as <strong>{profile.name}</strong></span>
          <button className="secondary" onClick={signOut}>Sign out</button>
        </> : checking ? <span role="status">Checking session…</span>
          : sessionError ? <button className="secondary" onClick={retry}>Retry session check</button>
          : <a className="text-button public-sign-in" href="#/sign-in">Sign in</a>}
      </div>
    </header>
    <main>
      <section className="public-hero">
        <div className="public-hero-copy">
          <h1>Try a digital <span>wallet</span></h1>
          <p>Send demo credits, follow every transaction, and see how loan repayments work in one wallet.</p>
          {profile ? <a className="primary" href={pagePath('Home')}>Open dashboard</a>
            : !checking && !sessionError && <a className="primary" href="#/register">Create an account</a>}
          {sessionError && <p role="alert">{sessionError}</p>}
        </div>
        <div className="public-card" aria-hidden="true">
          <div className="public-card-brand">
            <span className="brand-mark">R</span>
            <span className="public-card-title">Rose Wallet</span>
          </div>
          <span className="public-card-currency">CR</span>
          <RoseBloom placement="card-rose" />
          <span className="public-card-clasp" />
        </div>
      </section>
      <section className="public-offerings" aria-labelledby="offerings-heading">
        <h2 id="offerings-heading">What you can do with Rose Wallet</h2>
        <div className="public-features">
          <article><span className="entry-mark"><Icon name="Send" /></span><h3>Send money</h3><p>Add demo funds and send credits to another Rose Wallet.</p></article>
          <article><span className="entry-mark"><Icon name="Activity" /></span><h3>Track activity</h3><p>Filter your transactions and open receipts with shareable references.</p></article>
          <article><span className="entry-mark"><Icon name="Loans" /></span><h3>Explore loans</h3><p>Check eligibility, compare costs, and review a repayment schedule.</p></article>
          <article><span className="entry-mark"><Icon name="Notifications" /></span><h3>Catch up on alerts</h3><p>See incoming transfers and loan updates as they appear.</p></article>
        </div>
      </section>
    </main>
  </div>
}

function PinField({ id, label, value, onChange, error, newPin = false }: {
  id: string; label: string; value: string; onChange: (value: string) => void
  error?: string; newPin?: boolean
}) {
  const [visible, setVisible] = useState(false)

  useEffect(() => {
    if (!value) setVisible(false)
  }, [value])

  return <div className="field">
    <label htmlFor={id}>{label}</label>
    <div className="pin-controls">
      <input id={id} value={value} onChange={event => onChange(event.target.value)}
        type={visible ? 'text' : 'password'} inputMode="numeric" autoComplete={newPin ? 'new-password' : 'current-password'}
        maxLength={6} aria-invalid={error ? true : undefined} aria-describedby={error ? id + '-error' : undefined} />
      <button type="button" className="pin-toggle" aria-controls={id} aria-label={visible ? 'Hide PIN' : 'Show PIN'}
        onClick={() => setVisible(current => !current)}>
        <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7"
          strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          {visible ? <><path d="M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6-10-6-10-6Z" />
            <circle cx="12" cy="12" r="2.5" /></>
            : <><path d="M3 9s3 5 9 5 9-5 9-5" /><path d="m5 12-2 2m5 0-1 3m5-3v4m4-4 1 3m2-5 2 2" /></>}
        </svg>
      </button>
    </div>
    <FieldError id={id} error={error} />
  </div>
}

function SignIn({ initialMode, onSignedIn }: { initialMode: 'login' | 'register'; onSignedIn: () => Promise<void> }) {
  const [logoutPending, setLogoutPending] = useState(api.signOutPending)
  const [mode, setMode] = useState<'login' | 'register' | 'verify'>(initialMode)
  const [phone, setPhone] = useState('')
  const [name, setName] = useState('')
  const [pin, setPin] = useState('')
  const [otp, setOtp] = useState('')
  const [challenge, setChallenge] = useState<Challenge>()
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState('')
  const [error, setError] = useState('')
  const fields = useFieldErrors({ phone: check.phone, name: check.name, pin: check.pin, otp: check.code },
    { phone: 'auth-phone', name: 'auth-name', pin: 'auth-pin', otp: 'auth-otp' })
  const formHeading = useRef<HTMLHeadingElement>(null)
  const previousMode = useRef(mode)
  const heading = mode === 'login' ? 'Sign in' : mode === 'register' ? 'Create your wallet' : 'Verify your demo wallet'
  const action = mode === 'register' ? 'Get verification code' : mode === 'verify' ? 'Verify demo wallet' : 'Sign in'
  const progress = mode === 'register' ? 'Requesting a code…' : mode === 'verify' ? 'Verifying…' : 'Signing in…'

  useEffect(() => {
    const sync = () => setLogoutPending(api.signOutPending())
    sync()
    window.addEventListener('wallet:logout-complete', sync)
    window.addEventListener('storage', sync)
    return () => {
      window.removeEventListener('wallet:logout-complete', sync)
      window.removeEventListener('storage', sync)
    }
  }, [])

  useEffect(() => {
    if (previousMode.current !== mode) {
      previousMode.current = mode
      fields.clear()
      formHeading.current?.focus()
    }
  }, [mode])

  async function submit(event: FormEvent) {
    event.preventDefault()
    setError('')
    setStatus('')
    if (!fields.validate(mode === 'verify' ? { otp } : mode === 'register' ? { name, pin } : { phone, pin })) return
    setBusy(true)
    try {
      if (mode === 'register') {
        const registration = await api.register(name.trim(), pin)
        setChallenge(registration)
        setPhone(registration.walletId)
        setPin('')
        setMode('verify')
      } else if (mode === 'verify' && challenge) {
        await api.verify(challenge.challengeId, otp.trim())
        setOtp('')
        setChallenge(undefined)
        setMode('login')
        setStatus('Wallet verified. Sign in with your PIN.')
      } else {
        await api.login(phone.trim(), pin)
        setPin('')
        await onSignedIn()
      }
    } catch (failure) {
      const code = failure instanceof ApiError ? failure.code : ''
      const field = code === 'INVALID_PHONE' || code === 'PHONE_ALREADY_REGISTERED' ? 'phone'
        : code === 'INVALID_PIN' ? 'pin' : code === 'OTP_INVALID_OR_EXPIRED' ? 'otp' : undefined
      if (field) fields.show(field, errorText(failure), true)
      else setError(errorText(failure))
    } finally {
      setBusy(false)
    }
  }

  return <main className="auth-layout">
    <div className="auth-intro"><Brand />
      <h1>Your demo wallet</h1>
      <p>Practice with demo credits.</p>
      <RoseBloom placement="auth-rose" />
    </div>
    <section className="panel auth-panel" aria-labelledby="signin-title">
      <h2 id="signin-title" tabIndex={-1} ref={formHeading}>{heading}</h2>
      {logoutPending && <div className="notice">
        <p>Sign-out is pending. This browser will keep the wallet closed.</p>
        <button type="button" className="secondary" disabled={busy} onClick={async () => {
          setBusy(true)
          try { await api.logout(); setLogoutPending(false); setError('') }
          catch (failure) { setError(errorText(failure)) }
          finally { setBusy(false) }
        }}>Retry sign-out</button>
      </div>}
      {mode !== 'login' && <p className="auth-step">
        {mode === 'register' ? 'Step 1 of 2 · Set up your account' : 'Step 2 of 2 · Verify your demo wallet'}
      </p>}
      <form noValidate onSubmit={submit} aria-busy={busy}>
        {mode === 'login' && <TextField id="auth-phone" label="Wallet ID or mobile number" value={phone} error={fields.errors.phone}
          onValue={value => { setPhone(value); fields.change('phone', value) }}
          autoComplete="username" />}
        {mode === 'register' && <TextField id="auth-name" label="Name" value={name} error={fields.errors.name}
          onValue={value => { setName(value); fields.change('name', value) }}
          autoComplete="name" maxLength={100} />}
        {mode !== 'verify' && <PinField key={mode} id="auth-pin" label={mode === 'register' ? 'Create a PIN' : 'PIN'}
          value={pin} onChange={value => { setPin(value); fields.change('pin', value) }}
          error={fields.errors.pin} newPin={mode === 'register'} />}
        {mode === 'verify' && <>
          <p>Save your wallet ID for sign-in and transfers.</p>
          <p className="wallet-identifier"><strong>{challenge?.walletId}</strong></p>
          <CopyReference reference={challenge?.walletId ?? ''} label="wallet ID" />
          <p className="notice">Your demo code is <strong>{challenge?.mockOtp}</strong>. It expires in 5 minutes.</p>
          <TextField id="auth-otp" label="Verification code" value={otp} error={fields.errors.otp}
            onValue={value => { setOtp(value); fields.change('otp', value) }}
            inputMode="numeric" autoComplete="one-time-code" maxLength={6} />
        </>}
        {error && <p className="error" role="alert">{error}</p>}
        {status && <p role="status">{status}</p>}
        <button className="primary" disabled={busy}>{busy ? progress : action}</button>
      </form>
      <a className="text-button" href={mode === 'login' ? '#/register' : '#/sign-in'}
        onClick={event => {
          if (busy) {
            event.preventDefault()
          } else if (mode === 'login' && initialMode === 'register') {
            setStatus('')
            setError('')
            setPhone('')
            setName('')
            setMode('register')
          }
        }} aria-disabled={busy || undefined}>{mode === 'login' ? 'Create an account' : 'Back to sign in'}</a>
    </section>
  </main>
}

// Icon paths from Lucide (ISC licence), inlined to keep the bundle dependency-free.
const icons = {
  Home: <><path d="M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8" /><path d="M3 10a2 2 0 0 1 .709-1.528l7-6a2 2 0 0 1 2.582 0l7 6A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" /></>,
  Send: <><path d="M7 7h10v10" /><path d="M7 17 17 7" /></>,
  Activity: <><path d="M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" /><path d="M3 3v5h5" /><path d="M12 7v5l4 2" /></>,
  Loans: <><rect width="20" height="12" x="2" y="6" rx="2" /><circle cx="12" cy="12" r="2" /><path d="M6 12h.01M18 12h.01" /></>,
  Profile: <><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2" /><circle cx="12" cy="7" r="4" /></>,
  Notifications: <><path d="M10.268 21a2 2 0 0 0 3.464 0" /><path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326" /></>,
}

function Icon({ name }: { name: keyof typeof icons }) {
  return <svg className="tab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"
    strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" focusable="false">{icons[name]}</svg>
}

const tabs = ['Home', 'Send', 'Activity', 'Loans', 'Profile'] as const
type Screen = typeof tabs[number] | 'Notifications'
const pagePath = (screen: Screen) => '#/' + screen.toLowerCase()

function readLocation() {
  const [, page, id] = location.hash.split('/')
  const screen = [...tabs, 'Notifications' as const]
    .find(name => name.toLowerCase() === page) ?? 'Home'
  return { screen, transactionId: id }
}

function CopyReference({ reference, label = 'reference' }: { reference: string; label?: string }) {
  const [status, setStatus] = useState('')
  return <div className="copy-reference">
    <button type="button" className="text-button" onClick={async () => {
      try {
        await navigator.clipboard.writeText(reference)
        setStatus('Copied to clipboard.')
      } catch {
        setStatus('Select the ' + label + ' to copy it.')
      }
    }}>Copy {label}</button>
    <small role="status">{status}</small>
  </div>
}
type Pending = { actor: string; recipient: string; amount: number; key: string; label?: string }

function restorePending(actor: string): Pending | undefined {
  try {
    const value = JSON.parse(sessionStorage.getItem('rose.pending-transfer') ?? 'null') as Pending | null
    return value?.actor === actor ? value : undefined
  } catch { return undefined }
}

function Send({ profile, onChanged }: { profile: Profile; onChanged: () => Promise<void> }) {
  const actor = profile.phone
  const [pending, setPending] = useState(() => restorePending(actor))
  const [phone, setPhone] = useState(pending?.recipient ?? '')
  const [value, setValue] = useState(pending ? (pending.amount / 100).toFixed(2) : '')
  const [review, setReview] = useState(Boolean(pending))
  const [receipt, setReceipt] = useState<Receipt>()
  const [busy, setBusy] = useState(false)
  const [pin, setPin] = useState('')
  const [error, setError] = useState('')
  const heading = useRef<HTMLHeadingElement>(null)
  const [recipientLabel, setRecipientLabel] = useState(pending?.label)
  const amount = amountFrom(value)
  const fields = useFieldErrors({
    phone: (input: string) => check.phone(input, 'Enter the recipient’s wallet ID.')
      || (input.trim().replace(/^\+880/, '0') === actor.replace(/^\+880/, '0') ? 'Enter a mobile number other than your own.' : ''),
    amount: (input: string) => check.amount(input)
      || (amountFrom(input) > profile.balanceMinorUnits ? 'Enter an amount within your balance.'
        : amountFrom(input) > profile.dailyRemainingMinorUnits ? 'Enter an amount within your daily limit.' : ''),
  }, { phone: 'send-phone', amount: 'send-amount' })

  async function reviewTransfer(event: FormEvent) {
    event.preventDefault()
    setError('')
    if (!fields.validate({ phone, amount: value })) return
    setBusy(true)
    try {
      const recipient = phone.trim()
      const result = await api.recipient(recipient)
      setPhone(recipient)
      setRecipientLabel(result.label)
      setReview(true)
      heading.current?.focus()
    } catch (failure) { setError(errorText(failure)) }
    finally { setBusy(false) }
  }

  async function confirm(checkOnly = false) {
    const request = pending ?? { actor, recipient: phone.trim(), amount, key: crypto.randomUUID(), label: recipientLabel }
    if (!checkOnly) {
      setPending(request)
      sessionStorage.setItem('rose.pending-transfer', JSON.stringify(request))
    }
    setBusy(true)
    setError('')
    try {
      const result = checkOnly ? await api.operation(request.key)
        : await api.send(request.recipient, request.amount, request.key, pin)
      if (!result) {
        setError('No completed transfer found. Retrying may send the money.')
        return
      }
      setReceipt(result)
      setPending(undefined)
      sessionStorage.removeItem('rose.pending-transfer')
      await onChanged().catch(() => setError('Money sent. Refresh to update your balance.'))
      heading.current?.focus()
    } catch (failure) {
      setError(errorText(failure))
      if (!pending && !checkOnly && failure instanceof ApiError && failure.status >= 400
        && failure.status < 500 && failure.status !== 429) {
        setPending(undefined)
        sessionStorage.removeItem('rose.pending-transfer')
      }
    } finally { setPin(''); setBusy(false) }
  }

  return <section className="panel form-panel"><h2 ref={heading} tabIndex={-1}>{receipt ? 'Transfer complete' : review ? 'Review transfer' : 'Send money'}</h2>
    {receipt ? <><div className="receipt"><strong>{formatCredits(receipt.amountMinorUnits)}</strong><small>{dateText(receipt.createdAt)}</small>
      <dl><div><dt>To</dt><dd>{phone}</dd></div><div><dt>Reference</dt><dd>{receipt.transactionId}</dd></div></dl>
      <CopyReference reference={receipt.transactionId} /></div>
      <button className="secondary" onClick={() => { setReceipt(undefined); setReview(false); setPhone(''); setValue(''); setError('') }}>Send another transfer</button></>
      : review ? <><dl><div><dt>To</dt><dd>{phone}</dd></div>
        {recipientLabel && <div><dt>Recipient label</dt><dd>{recipientLabel}</dd></div>}
        <div><dt>Amount</dt><dd>{formatCredits(amount)}</dd></div></dl>
        {amount >= 1_000_000 && <PinField id="send-pin" label="Confirm with your PIN" value={pin} onChange={setPin} />}
        {pending && !busy && <p className="notice">Check the status or retry the transfer. Retrying may send the money.</p>}
        <div className="button-row"><button className="primary" disabled={busy || amount >= 1_000_000 && !/^\d{5,6}$/.test(pin)}
          onClick={() => void confirm()}>{busy ? 'Working…' : pending ? 'Retry transfer' : 'Confirm transfer'}</button>
          {pending && <button className="secondary" disabled={busy} onClick={() => void confirm(true)}>Check transfer status</button>}
          {!pending && <button className="secondary" disabled={busy} onClick={() => { setReview(false); setError('') }}>Edit transfer</button>}</div></>
        : <form noValidate onSubmit={reviewTransfer}>
          <TextField id="send-phone" label="Recipient wallet ID or mobile number" value={phone} error={fields.errors.phone}
            onValue={input => { setPhone(input); fields.change('phone', input) }}
            autoComplete="off" />
          <TextField id="send-amount" label="Amount in credits" value={value} error={fields.errors.amount}
            onValue={input => { setValue(input); fields.change('amount', input) }}
            inputMode="decimal" describedBy="send-limits" />
          <dl id="send-limits" className="form-context"><div><dt>Available balance</dt><dd>{formatCredits(profile.balanceMinorUnits)}</dd></div>
            <div><dt>Daily limit left</dt><dd>{formatCredits(profile.dailyRemainingMinorUnits)}</dd></div></dl>
          <button className="primary" disabled={busy}>{busy ? 'Checking recipient…' : 'Review transfer'}</button></form>}
    {error && <p className="error" role="alert">{error}</p>}
  </section>
}

function entryName(entry: Entry) {
  if (entry.type === 'FAUCET') return 'Demo funds'
  if (entry.type === 'LOAN_DISBURSEMENT') return 'Loan funds'
  if (entry.type === 'LOAN_REPAYMENT') return 'Loan payment'
  return entry.direction === 'IN' ? 'Money received' : 'Money sent'
}

function Activity({ entries, select, grouped = false }: { entries: Entry[]; select: (id: string) => void; grouped?: boolean }) {
  const days = new Map<string, Entry[]>()
  for (const entry of entries) {
    const day = grouped ? dayText(entry.createdAt) : ''
    const group = days.get(day) ?? []
    group.push(entry)
    days.set(day, group)
  }
  return <>{Array.from(days, ([day, group]) => <div className="activity-group" key={day}>
    {day && <h2 className="day-heading">{day}</h2>}
    <ul className="activity">{group.map(entry => <li key={entry.transactionId}>
    <button onClick={() => select(entry.transactionId)}>
      <span className="entry-mark" aria-hidden="true">{entry.direction === 'IN' ? '+' : '−'}</span>
      <span className="entry-name"><strong>{entryName(entry)}</strong><small>{grouped ? clockText(entry.createdAt) : dateText(entry.createdAt)}</small></span>
      <span className={entry.direction === 'IN' ? 'money incoming' : 'money'}>{entry.direction === 'IN' ? '+' : '−'}{formatCredits(entry.amountMinorUnits)}</span>
    </button>
  </li>)}</ul></div>)}</>
}

const annualPercent = (bps: number) => (bps / 100).toLocaleString('en-GB') + '%'
const monthlyPercent = (bps: number) => (bps / 1200).toLocaleString('en-GB', { maximumFractionDigits: 4 }) + '%'

function RepaymentSchedule({ rows, remaining = false }: {
  rows: Array<{ sequence: number; dueDate: string; principalMinorUnits: number; interestMinorUnits: number; overdue?: boolean }>
  remaining?: boolean
}) {
  return <>
    <h3>Repayment schedule</h3>
    {remaining && <p>Amounts below show what’s left to pay for each instalment.</p>}
    <dl className="repayment-schedule">{rows.map(row => <div key={row.sequence}>
      <dt><span>{dayText(row.dueDate)}</span>{row.overdue && <small>Overdue</small>}</dt>
      <dd>{formatCredits(row.principalMinorUnits + row.interestMinorUnits)}
        <small>{formatCredits(row.principalMinorUnits)} principal + {formatCredits(row.interestMinorUnits)} interest</small>
      </dd>
    </div>)}</dl>
  </>
}

function Loans({ actor, onChanged }: { actor: string; onChanged: () => Promise<void> }) {
  const [amount, setAmount] = useState('1000')
  const [months, setMonths] = useState('3')
  const [quote, setQuote] = useState<LoanQuote>()
  const [busy, setBusy] = useState(false)
  const [failure, setFailure] = useState('')
  const [eligibility, setEligibility] = useState<LoanEligibility>()
  const [active, setActive] = useState<LoanStatus>()
  const [pin, setPin] = useState('')
  const [payment, setPayment] = useState('')
  const [confirmation, setConfirmation] = useState<'borrow' | 'payment' | 'payoff'>()
  const [message, setMessage] = useState('')
  const [refreshFailure, setRefreshFailure] = useState('')
  const [stalePayoff, setStalePayoff] = useState(false)
  const [checkingOperation, setCheckingOperation] = useState(false)
  const [checking, setChecking] = useState(true)
  const pendingPrefix = 'rose.pending-loan:' + actor + ':'
  const pendingOperations = Object.keys(localStorage).filter(key => key.startsWith(pendingPrefix))
  const legacy = sessionStorage.getItem('rose.pending-loan')?.split('|')
  const legacyOperation = legacy?.[0].startsWith(actor + ':') ? legacy : undefined
  const nextDue = active?.instalments.find(row => row.principalMinorUnits + row.interestMinorUnits > 0)
  const fields = useFieldErrors({
    amount: (input: string) => check.amount(input, 'Enter a loan amount.')
      || (amountFrom(input) < 100_000 || amountFrom(input) > 1_000_000 ? 'Enter an amount from CR 1,000 to CR 10,000.' : ''),
    payment: (input: string) => check.amount(input, 'Enter a payment amount.')
      || (active && amountFrom(input) > active.dueMinorUnits ? 'Enter an amount up to ' + formatCredits(active.dueMinorUnits) + '.' : ''),
    pin: check.pin,
  }, { amount: 'loan-amount', payment: 'loan-payment', pin: 'loan-pin' })
  const eligibilityMessages: Record<string, string> = {
    ACCOUNT_LOCKED: 'Your wallet is locked.',
    ACCOUNT_TOO_NEW: 'Your wallet is too new to borrow.',
    ACTIVE_LOAN: 'Pay off your current loan before borrowing again.',
    PORTFOLIO_LIMIT: 'Demo loan funds have run out.',
  }

  async function refresh() {
    const info = await api.loanEligibility()
    const loan = info.activeLoanId ? await api.loanStatus(info.activeLoanId) : undefined
    setEligibility(info)
    setActive(loan)
    setStalePayoff(false)
  }

  async function refreshBalances() {
    setRefreshFailure('')
    try { await Promise.all([refresh(), onChanged()]) }
    catch { setRefreshFailure('Couldn’t update loan details and wallet balance.') }
  }

  async function checkOperation(store: string, reference: string) {
    setCheckingOperation(true)
    setFailure('')
    setMessage('')
    try {
      const result = await api.operation(reference)
      if (result) {
        if (store === 'rose.pending-loan') sessionStorage.removeItem(store)
        else localStorage.removeItem(store)
        setMessage('Loan transaction recorded. Reference: ' + result.transactionId)
        await refreshBalances()
      } else {
        setFailure('No completed transaction found. Check again before retrying.')
      }
    } catch (error) { setFailure(errorText(error)) }
    finally { setCheckingOperation(false) }
  }

  function loadLoan() {
    setChecking(true)
    setFailure('')
    void refresh().catch(error => setFailure(errorText(error))).finally(() => setChecking(false))
  }

  useEffect(loadLoan, [])

  async function calculate(event: FormEvent) {
    event.preventDefault()
    if (!fields.validate({ amount })) return
    setBusy(true)
    setQuote(undefined)
    setFailure('')
    try { setQuote(await api.quote(amountFrom(amount), Number(months))) }
    catch (error) { setQuote(undefined); setFailure(errorText(error)) }
    finally { setBusy(false) }
  }

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!confirmation || !fields.validate({ pin })) return
    const expected = confirmation === 'borrow' ? quote?.principalMinorUnits
      : confirmation === 'payoff' ? active?.payoffMinorUnits : amountFrom(payment)
    if (!expected) return
    const binding = [actor, confirmation, active?.loanId ?? months, expected].join(':')
    const store = 'rose.pending-loan:' + binding
    const previous = sessionStorage.getItem('rose.pending-loan')?.split('|')
    const priorKey = localStorage.getItem(store) ?? (previous?.[0] === binding ? previous[1] : undefined)
    const key = priorKey ?? crypto.randomUUID()
    localStorage.setItem(store, key)
    if (previous?.[0] === binding) sessionStorage.removeItem('rose.pending-loan')
    setBusy(true)
    setFailure('')
    setMessage('')
    try {
      const recorded = priorKey ? await api.operation(key) : undefined
      if (confirmation === 'borrow' && quote) {
        if (!recorded) await api.borrow(quote.principalMinorUnits, quote.months, pin, key)
        setMessage('Loan funds added to your wallet.')
      } else if (active) {
        const details = confirmation === 'payoff' ? { mode: 'PAYOFF' as const, maximumMinorUnits: expected }
          : { amountMinorUnits: expected }
        if (!recorded) await api.repay(active.loanId, details, pin, key)
        setMessage(confirmation === 'payoff' ? 'Loan paid in full.' : 'Payment recorded.')
      }
      localStorage.removeItem(store)
      setConfirmation(undefined)
      setQuote(undefined)
      setPayment('')
      await refreshBalances()
    } catch (error) {
      if (error instanceof ApiError && (error.code === 'INVALID_CONFIRMATION_PIN' || error.code === 'INVALID_PIN')) {
        fields.show('pin', 'The PIN is incorrect.', true)
      } else if (error instanceof ApiError && error.code === 'PAYOFF_RECONFIRMATION_REQUIRED') {
        setConfirmation(undefined)
        setStalePayoff(true)
        setFailure('The payoff changed. Review the updated amount before confirming again.')
        await refreshBalances()
      } else setFailure(errorText(error))
      if (!priorKey && error instanceof ApiError && error.status < 500 && error.status !== 429) {
        localStorage.removeItem(store)
      }
    } finally {
      setPin('')
      setBusy(false)
    }
  }

  return <section className="panel form-panel"><h2>{active ? 'Your loan' : 'Loan quote'}</h2>
    {failure && <p className="error" role="alert">{failure}</p>}
    {message && <p className="notice" role="status">{message}</p>}
    {refreshFailure && <div><p className="error" role="alert">{refreshFailure}</p>
      <button className="secondary" onClick={() => void refreshBalances()}>Refresh loan and balance</button></div>}
    {(pendingOperations.length > 0 || legacyOperation) && <div className="notice">
      <p>Pending loan transactions</p>
      <ul>{pendingOperations.map(store => {
        const [kind, , amount] = store.slice(pendingPrefix.length).split(':')
        const reference = localStorage.getItem(store)
        return reference && <li key={store}>
          {kind === 'borrow' ? 'Loan' : kind === 'payoff' ? 'Payoff' : 'Payment'} {formatCredits(Number(amount))}
          {' '}<button type="button" className="secondary" disabled={busy || checkingOperation}
            onClick={() => void checkOperation(store, reference)}>Check status</button>
        </li>
      })}
        {legacyOperation && <li>Earlier loan transaction{' '}
          <button type="button" className="secondary" disabled={busy || checkingOperation}
            onClick={() => void checkOperation('rose.pending-loan', legacyOperation[1])}>Check status</button></li>}
      </ul>
    </div>}
    {checking ? <p role="status">Checking loan status…</p>
    : !eligibility ? <button className="secondary" onClick={loadLoan}>Try again</button>
    : active ? <>
      <dl><div><dt>Due now</dt><dd>{formatCredits(active.dueMinorUnits)}</dd></div>
        {nextDue && <div><dt>{nextDue.overdue ? 'Overdue since' : 'Next due date'}</dt><dd>{dayText(nextDue.dueDate)}</dd></div>}
        <div><dt>Fixed annual interest rate</dt><dd>{annualPercent(active.annualRateBps)}</dd></div>
        <div><dt>Principal left</dt><dd>{formatCredits(active.outstandingMinorUnits)}</dd></div>
        <div><dt>Interest included in today’s payoff</dt><dd>{formatCredits(active.payoffMinorUnits - active.outstandingMinorUnits)}</dd></div>
        <div><dt>Payoff today</dt><dd>{formatCredits(active.payoffMinorUnits)}</dd></div></dl>
      <RepaymentSchedule rows={active.instalments} remaining />
      {!confirmation && <>
        {active.dueMinorUnits > 0 && <TextField id="loan-payment" label="Payment in credits" value={payment} error={fields.errors.payment}
          onValue={input => { setPayment(input); fields.change('payment', input) }}
          inputMode="decimal" />}
        <div className="button-row">
          {active.dueMinorUnits > 0 && <button className="primary" onClick={() => {
            if (fields.validate({ payment })) setConfirmation('payment')
          }}>Review payment</button>}
          <button className="secondary" disabled={stalePayoff} onClick={() => setConfirmation('payoff')}>Review payoff</button>
        </div>
      </>}
    </> : <>
    <div className="loan-explainer">
      <strong>{annualPercent(eligibility.annualRateBps)} fixed annual interest</strong>
      <p>The monthly rate is {monthlyPercent(eligibility.annualRateBps)}. It applies to the amount you still owe,
        so the interest portion usually falls as you pay down the loan. There are no fees.</p>
    </div>
    {eligibility.eligible ? <p className="notice">You can borrow up to {formatCredits(eligibility.maximumMinorUnits)}.</p>
      : <div className="notice"><strong>Borrowing unavailable</strong>
        <ul>{eligibility.reasons.map(reason => <li key={reason}>{eligibilityMessages[reason] ?? 'Try again later.'}</li>)}</ul></div>}
    {!confirmation && <form noValidate onSubmit={calculate}>
      <TextField id="loan-amount" label="Amount in credits" value={amount} error={fields.errors.amount}
        onValue={input => { setAmount(input); setQuote(undefined); fields.change('amount', input) }}
        inputMode="decimal" disabled={busy} />
      <label>Repayment term<select value={months} disabled={busy} onChange={event => { setMonths(event.target.value); setQuote(undefined) }}>
        {[3, 6, 12].map(option => <option key={option} value={option}>{option} months</option>)}</select></label>
      <button className="primary" disabled={busy}>{busy ? 'Calculating…' : 'Calculate quote'}</button>
    </form>}
    {quote && <div className="quote-result" aria-live="polite">
      <dl><div><dt>Amount borrowed</dt><dd>{formatCredits(quote.principalMinorUnits)}</dd></div>
        <div><dt>Total interest over {quote.months} months</dt><dd>{formatCredits(quote.interestMinorUnits)}</dd></div>
        <div><dt>Total repayment</dt><dd>{formatCredits(quote.totalMinorUnits)}</dd></div>
        <div><dt>Typical monthly payment</dt><dd>{formatCredits(quote.regularPaymentMinorUnits)}</dd></div></dl>
      <details className="loan-explainer">
        <summary>How we calculate your payments</summary>
        <p><strong>Monthly rate</strong> {annualPercent(quote.annualRateBps)} ÷ 12 ≈ {monthlyPercent(quote.annualRateBps)}</p>
        <p><strong>First month’s interest</strong> {formatCredits(quote.principalMinorUnits)} × monthly rate ≈ {formatCredits(quote.instalments[0].interestMinorUnits)}</p>
        <p><strong>Total repayment</strong> {formatCredits(quote.principalMinorUnits)} borrowed + {formatCredits(quote.interestMinorUnits)} interest = {formatCredits(quote.totalMinorUnits)}</p>
      </details>
      <RepaymentSchedule rows={quote.instalments} />
      {!confirmation && eligibility?.eligible && quote.principalMinorUnits <= eligibility.maximumMinorUnits
        && <button className="primary" onClick={() => setConfirmation('borrow')}>Review loan</button>}
      {eligibility.eligible && quote.principalMinorUnits > eligibility.maximumMinorUnits &&
        <p className="notice">This quote is above your borrowing limit.</p>}
    </div>}
    </>}
    {confirmation && <form noValidate onSubmit={submit}>
      <dl className="form-context"><div><dt>{confirmation === 'borrow' ? 'You’ll receive' : 'You’ll pay'}</dt>
        <dd>{formatCredits(confirmation === 'borrow' ? quote?.principalMinorUnits ?? 0
          : confirmation === 'payoff' ? active?.payoffMinorUnits ?? 0 : amountFrom(payment))}</dd></div></dl>
      <PinField id="loan-pin" label="Confirm with your PIN" value={pin} error={fields.errors.pin}
        onChange={value => { setPin(value); fields.change('pin', value) }} />
      <div className="button-row"><button className="primary" disabled={busy}>
        {confirmation === 'borrow' ? 'Take demo loan' : confirmation === 'payoff' ? 'Pay off loan' : 'Confirm payment'}
      </button><button type="button" className="secondary" disabled={busy}
        onClick={() => { setConfirmation(undefined); setPin(''); fields.clear() }}>Cancel</button></div>
    </form>}
  </section>
}

function loadReadNotices(key: string): Set<string> {
  try {
    const stored: unknown = JSON.parse(localStorage.getItem(key) ?? '[]')
    return new Set(Array.isArray(stored) ? stored.filter((id): id is string => typeof id === 'string') : [])
  } catch {
    return new Set()
  }
}

function Dashboard({ initial, signOut }: { initial: Profile; signOut: () => void }) {
  const [profile, setProfile] = useState(initial)
  const [{ screen, transactionId }, setRoute] = useState(readLocation)
  const heading = useRef<HTMLHeadingElement>(null)
  const inbox = useRef<HTMLDetailsElement>(null)
  const noticeKey = 'rose-wallet:read-notices:' + initial.phone
  const [readNotices, setReadNotices] = useState(() => loadReadNotices(noticeKey))
  const activityRequest = useRef<AbortController | null>(null)
  const [visible, setVisible] = useState(false)
  const [entries, setEntries] = useState<Entry[]>([])
  const [notices, setNotices] = useState<Notice[]>([])
  const [noticeState, setNoticeState] = useState<'loading' | 'ready' | 'error'>('loading')
  const [filter, setFilter] = useState('')
  const [cursor, setCursor] = useState<string | null>(null)
  const [detail, setDetail] = useState<Entry>()
  const [detailError, setDetailError] = useState('')
  const [activityError, setActivityError] = useState('')
  const [activityBusy, setActivityBusy] = useState(true)
  const [activityReload, setActivityReload] = useState(0)
  const [detailReload, setDetailReload] = useState(0)
  const [noticeReload, setNoticeReload] = useState(0)
  const [funding, setFunding] = useState(false)
  const [fundAmount, setFundAmount] = useState('500')
  const [fundRequest, setFundRequest] = useState<{ key: string; amount: number }>()
  const [fundError, setFundError] = useState('')
  const [fundStatus, setFundStatus] = useState('')
  const fundFields = useFieldErrors({ amount: (value: string) => check.amount(value.trim()) }, { amount: 'fund-amount' })

  useEffect(() => {
    const update = () => setRoute(readLocation())
    window.addEventListener('hashchange', update)
    return () => window.removeEventListener('hashchange', update)
  }, [])

  useEffect(() => { heading.current?.focus() }, [screen, transactionId])

  useEffect(() => {
    if (inbox.current) inbox.current.open = screen === 'Notifications' && !transactionId
  }, [screen, transactionId])

  useEffect(() => {
    const close = (event: PointerEvent) => {
      if (inbox.current?.open && event.target instanceof Node && !inbox.current.contains(event.target)) {
        inbox.current.open = false
      }
    }
    document.addEventListener('pointerdown', close)
    return () => document.removeEventListener('pointerdown', close)
  }, [])

  useEffect(() => {
    const sync = (event: StorageEvent) => {
      if (event.key === noticeKey || event.key === null) setReadNotices(loadReadNotices(noticeKey))
    }
    window.addEventListener('storage', sync)
    return () => window.removeEventListener('storage', sync)
  }, [noticeKey])

  useEffect(() => {
    if (screen !== 'Home' && screen !== 'Activity' && screen !== 'Notifications') return
    const request = new AbortController()
    activityRequest.current = request
    setActivityBusy(true)
    setActivityError('')
    setEntries([])
    setCursor(null)
    api.history(screen === 'Activity' ? filter : undefined).then(page => {
      if (!request.signal.aborted) { setEntries(page.items); setCursor(page.nextCursor) }
    }).catch(failure => { if (!request.signal.aborted) setActivityError(errorText(failure)) })
      .finally(() => { if (!request.signal.aborted) setActivityBusy(false) })
    return () => request.abort()
  }, [screen, filter, profile.balanceMinorUnits, activityReload])

  useEffect(() => {
    let active = true
    let pending = false
    const load = async () => {
      if (pending || document.hidden) return
      pending = true
      try {
        const items = await api.notifications()
        if (active) { setNotices(items); setNoticeState('ready') }
      } catch {
        if (active) setNoticeState('error')
      } finally { pending = false }
    }
    void load()
    const timer = window.setInterval(load, 15_000)
    document.addEventListener('visibilitychange', load)
    return () => {
      active = false
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', load)
    }
  }, [noticeReload])

  useEffect(() => {
    if (!transactionId) return
    let active = true
    setDetail(undefined)
    setDetailError('')
    api.detail(transactionId).then(entry => { if (active) setDetail(entry) })
      .catch(failure => { if (active) setDetailError(errorText(failure)) })
    return () => { active = false }
  }, [transactionId, detailReload])

  async function refreshProfile() {
    setNoticeReload(value => value + 1)
    setProfile(await api.me())
  }

  async function fund(event: FormEvent) {
    event.preventDefault()
    if (funding || (!fundRequest && !fundFields.validate({ amount: fundAmount }))) return
    const request = fundRequest ?? { key: crypto.randomUUID(), amount: amountFrom(fundAmount.trim()) }
    setFundRequest(request)
    setFunding(true)
    setFundError('')
    setFundStatus('')
    try {
      const receipt = await api.fund(request.amount, request.key)
      setFundRequest(undefined)
      setFundStatus(formatCredits(receipt.amountMinorUnits) + ' added.')
      await refreshProfile().catch(() => setFundError('Refresh to update your balance.'))
    } catch (failure) {
      setFundError(errorText(failure))
      if (failure instanceof ApiError && failure.status < 500 && failure.status !== 429) setFundRequest(undefined)
    }
    finally { setFunding(false) }
  }

  function select(id: string) {
    location.hash = pagePath(screen) + '/' + encodeURIComponent(id)
  }

  async function more() {
    const request = activityRequest.current
    if (!cursor || !request || activityBusy) return
    setActivityBusy(true)
    setActivityError('')
    try {
      const page = await api.history(filter, cursor)
      if (request.signal.aborted) return
      setEntries(previous => [...previous, ...page.items])
      setCursor(page.nextCursor)
    } catch (failure) { if (!request.signal.aborted) setActivityError(errorText(failure)) }
    finally { if (!request.signal.aborted) setActivityBusy(false) }
  }

  const visibleNotices = notices.filter(item => item.type !== 'FAUCET_COMMITTED')
  const unreadCount = visibleNotices.filter(item => !readNotices.has(item.id)).length

  function openNotice(item: Notice) {
    const next = new Set([...loadReadNotices(noticeKey), ...readNotices, item.id])
    setReadNotices(next)
    try { localStorage.setItem(noticeKey, JSON.stringify([...next].slice(-500))) } catch { /* Keep the in-memory read state. */ }
    if (inbox.current) inbox.current.open = false
    select(item.transactionId)
  }
  const activityStatus = activityError ? <div className="list-state"><p role="alert">{activityError}</p>
    {!cursor && <button className="secondary" onClick={() => setActivityReload(value => value + 1)}>Try again</button>}</div>
    : activityBusy ? <p className="empty" role="status">Loading activity…</p>
      : !entries.length && <p className="empty">{screen === 'Activity' && filter ? 'No matching transactions.' : 'No transactions yet.'}</p>

  return <div className="app-shell">
    <header className="top"><Brand /><nav aria-label="Wallet">
      {tabs.map(page => <a key={page} href={pagePath(page)}
        aria-current={screen === page ? 'page' : undefined}><Icon name={page} />{page}</a>)}
    </nav><div className="wallet-header-actions"><details className="inbox" ref={inbox} onKeyDown={event => {
      if (event.key === 'Escape' && inbox.current?.open) {
        inbox.current.open = false
        inbox.current.querySelector('summary')?.focus()
      }
    }}>
      <summary className="secondary notification-link"><Icon name="Notifications" />Notifications
        <span className="notification-count" role="status">{unreadCount > 0 && <><span aria-hidden="true">{unreadCount}</span><span className="visually-hidden">{unreadCount} unread</span></>}</span>
      </summary>
      <section className="panel inbox-panel" aria-label="Notification inbox">
        <h2>Notifications</h2>
        {noticeState === 'loading' && <p role="status">Loading notifications…</p>}
        {noticeState === 'error' && <div className="list-state"><p role="alert">Couldn’t refresh notifications.</p>
          <button className="secondary" onClick={() => setNoticeReload(value => value + 1)}>Try again</button></div>}
        {noticeState === 'ready' && !visibleNotices.length && <p>No notifications yet.</p>}
        <ul className="activity">
          {visibleNotices.map(item => <li key={item.id}>
            <button className={readNotices.has(item.id) ? undefined : 'unread-notice'} onClick={() => openNotice(item)}>
              <span className="entry-mark"><Icon name="Notifications" /></span>
              <span className="entry-name"><strong>{item.type === 'TRANSFER_COMMITTED' ? 'Incoming transfer'
                : item.type === 'LOAN_DISBURSEMENT_COMMITTED' ? 'Loan funds added' : 'Loan payment recorded'}</strong>
                <small>{dateText(item.createdAt)}</small></span>
              {!readNotices.has(item.id) && <span className="unread-dot"><span className="visually-hidden">Unread</span></span>}
            </button>
          </li>)}
        </ul>
      </section>
    </details><button className="secondary" onClick={signOut}>Sign out</button></div></header>
    <main className="workspace">
      <h1 ref={heading} tabIndex={-1} className="page-heading">{transactionId ? 'Transaction details' : screen === 'Home' ? 'Hello, ' + profile.name : screen}</h1>
      <div className={screen === 'Home' && !transactionId ? 'home-grid' : 'home-grid tool-active'}>
        <section className="balance-card">
          <RoseBloom placement="balance-rose" />
          <span className="eyebrow">Demo wallet</span>
          <div className="balance-heading"><h2>Available balance</h2><button className="text-button" aria-pressed={visible}
            onClick={() => setVisible(!visible)}>{visible ? 'Hide balance' : 'Show balance'}</button></div>
          <p className="balance-value">{visible ? formatCredits(profile.balanceMinorUnits) : 'CR  •••••'}</p>
          {screen !== 'Send' && <div className="button-row"><a className="primary" href={pagePath('Send')}>Send money</a></div>}
          <form className="fund-form" noValidate onSubmit={fund}>
            <TextField id="fund-amount" label="Demo funds amount in credits" value={fundAmount} inputMode="decimal"
              disabled={Boolean(fundRequest)} error={fundFields.errors.amount}
              onValue={value => {
                setFundAmount(value)
                fundFields.change('amount', value)
                setFundError('')
                setFundStatus('')
              }} />
            <button className="secondary" disabled={funding}>
              {funding ? 'Adding funds…' : fundRequest ? 'Retry adding ' + formatCredits(fundRequest.amount) : 'Add demo funds'}
            </button>
          </form>
          {fundStatus && <p className="notice" role="status">{fundStatus}</p>}
          {fundError && <p className="error" role="alert">{fundError}</p>}
        </section>
        <div className="dashboard-tool" key={screen + '/' + (transactionId ?? '')}>
      {transactionId ? <section className="panel form-panel">
        {detail?.transactionId === transactionId ? <><dl>
          <div><dt>Type</dt><dd>{entryName(detail)}</dd></div>
          <div><dt>Amount</dt><dd>{detail.direction === 'IN' ? '+' : '−'}{formatCredits(detail.amountMinorUnits)}</dd></div>
          <div><dt>Date</dt><dd>{dateText(detail.createdAt)}</dd></div>
          <div><dt>Reference</dt><dd>{detail.transactionId}</dd></div></dl>
          <CopyReference reference={detail.transactionId} /></>
          : detailError ? <div className="list-state"><p role="alert">{detailError}</p>
            <button className="secondary" onClick={() => setDetailReload(value => value + 1)}>Try again</button></div>
            : <p role="status">Loading transaction…</p>}
        <a className="secondary" href={pagePath(screen)}>Back to {screen.toLowerCase()}</a></section>
      : screen === 'Home' || screen === 'Notifications' ? <section className="panel"><div className="section-heading"><h2>Recent activity</h2><a className="text-button" href={pagePath('Activity')}>View all</a></div>
          {activityStatus}<Activity entries={entries.slice(0, 5)} select={select} /></section>
      : screen === 'Send' ? <Send profile={profile} onChanged={refreshProfile} />
      : screen === 'Activity' ? <section className="panel"><div className="section-heading">
          <label className="filter">Transaction type<select value={filter} onChange={e => setFilter(e.target.value)}>
            <option value="">All activity</option><option value="TRANSFER">Transfers</option><option value="FAUCET">Demo funds</option>
            <option value="LOAN_DISBURSEMENT">Loan funds</option><option value="LOAN_REPAYMENT">Loan payments</option></select></label></div>
          <Activity entries={entries} select={select} grouped />{activityStatus}
          {cursor && <button className="secondary" disabled={activityBusy} onClick={() => void more()}>{activityError ? 'Try again' : 'Load more'}</button>}</section>
      : screen === 'Loans' ? <Loans actor={profile.phone} onChanged={refreshProfile} />
      : <section className="panel form-panel"><dl>
          <div><dt>Name</dt><dd>{profile.name}</dd></div><div><dt>Wallet ID</dt><dd>{profile.phone}</dd></div>
          <div><dt>Sent today</dt><dd>{formatCredits(profile.dailyUsedMinorUnits)}</dd></div><div><dt>Remaining daily limit</dt><dd>{formatCredits(profile.dailyRemainingMinorUnits)}</dd></div></dl></section>}
        </div>
      </div>
    </main>
  </div>
}

function WalletSession({ route }: { route: string }) {
  const [profile, setProfile] = useState<Profile>()
  const [checking, setChecking] = useState(true)
  const [startupError, setStartupError] = useState('')
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    let active = true
    api.me().then(data => { if (active) setProfile(data) }).catch(error => {
      if (active && !(error instanceof ApiError && error.status === 401)) setStartupError(errorText(error))
    })
      .finally(() => { if (active) setChecking(false) })
    const logout = () => setProfile(undefined)
    window.addEventListener('wallet:logout', logout)
    return () => { active = false; window.removeEventListener('wallet:logout', logout) }
  }, [attempt])
  const authPage = route === '#/sign-in' || route === '#/register'
  const publicPage = !route || route === '#/'
  useEffect(() => {
    if (publicPage || checking || startupError) return
    if (profile && authPage) location.replace(pagePath('Home'))
    if (!profile && !authPage) location.replace('#/sign-in')
  }, [checking, profile, authPage, publicPage, startupError])

  function retry() {
    setChecking(true)
    setStartupError('')
    setAttempt(value => value + 1)
  }

  function signOut() {
    void api.logout().catch(() => undefined)
    setProfile(undefined)
    if (!publicPage) location.replace('#/sign-in')
  }

  if (publicPage) return <Homepage profile={profile} checking={checking}
    sessionError={startupError} retry={retry} signOut={signOut} />
  if (startupError) {
    return <main className="loading"><Brand /><p role="alert">{startupError}</p>
      <button className="secondary" onClick={retry}>Retry opening wallet</button></main>
  }
  if (checking || Boolean(profile) === authPage) {
    return <main className="loading" role="status"><Brand />Opening your wallet…</main>
  }
  if (profile) return <Dashboard key={profile.phone} initial={profile} signOut={signOut} />
  return <SignIn key={route} initialMode={route === '#/register' ? 'register' : 'login'}
    onSignedIn={async () => setProfile(await api.me())} />
}

function App() {
  const [route, setRoute] = useState(location.hash)
  useEffect(() => {
    const update = () => setRoute(location.hash)
    window.addEventListener('hashchange', update)
    return () => window.removeEventListener('hashchange', update)
  }, [])
  return <WalletSession route={route} />
}

createRoot(document.getElementById('root')!).render(<App />)
if ('serviceWorker' in navigator && !location.port.startsWith('517')) {
  window.addEventListener('load', () => { void navigator.serviceWorker.register('/sw.js').catch(() => undefined) })
}
