export type Profile = { name: string; phone: string; balanceMinorUnits: number; dailyUsedMinorUnits: number; dailyRemainingMinorUnits: number }
export type Receipt = { transactionId: string; amountMinorUnits: number; createdAt: string }
export type Entry = Receipt & { type: string; direction: 'IN' | 'OUT' }
export type Page = { items: Entry[]; nextCursor: string | null }
export type Challenge = { challengeId: string; mockOtp: string; walletId: string }
export type Notice = { id: string; type: string; transactionId: string; createdAt: string }
export type LoanQuote = {
  principalMinorUnits: number; annualRateBps: number; months: number; regularPaymentMinorUnits: number
  interestMinorUnits: number; totalMinorUnits: number
  instalments: { sequence: number; dueDate: string; principalMinorUnits: number; interestMinorUnits: number; paymentMinorUnits: number }[]
}
export type LoanEligibility = {
  eligible: boolean; maximumMinorUnits: number; reasons: string[]; activeLoanId: string | null; annualRateBps: number
}
export type LoanStatus = {
  loanId: string; status: 'ACTIVE' | 'CLOSED'; principalMinorUnits: number; outstandingMinorUnits: number
  dueMinorUnits: number; payoffMinorUnits: number; annualRateBps: number
  instalments: { sequence: number; dueDate: string; principalMinorUnits: number; interestMinorUnits: number; overdue: boolean }[]
}

let token: string | undefined
let refreshFlight: Promise<void> | undefined
let sessionGeneration = 0
let usesPaisaFields = false
const signedOutKey = 'rose.signed-out'
const channel = typeof BroadcastChannel === 'undefined' ? null : new BroadcastChannel('rose-wallet-session')

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string) {
    super(code)
  }
}

channel?.addEventListener('message', ({ data }) => {
  if (data === 'logout') {
    token = undefined
    sessionGeneration++
    window.dispatchEvent(new Event('wallet:logout'))
  }
})

async function request<T>(path: string, options: RequestInit = {}, authenticated = false): Promise<T> {
  const headers = new Headers(options.headers)
  if (options.body) headers.set('Content-Type', 'application/json')
  if (authenticated && token) headers.set('Authorization', 'Bearer ' + token)
  const response = await fetch('/api/v1' + path, { ...options, headers, credentials: 'same-origin', cache: 'no-store' })
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}))
    throw new ApiError(response.status, problem.code ?? 'REQUEST_FAILED')
  }
  if (response.status === 204) return undefined as T
  return JSON.parse(await response.text(), (key, value) => {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) return value
    if (path === '/me' && key === '') {
      usesPaisaFields = !Object.hasOwn(value, 'balanceMinorUnits') && Object.hasOwn(value, 'balancePaisa')
    }
    for (const field of Object.keys(value)) {
      if (!field.endsWith('Paisa')) continue
      const minorUnitsField = field.replace(/Paisa$/, 'MinorUnits')
      if (!Object.hasOwn(value, minorUnitsField)) value[minorUnitsField] = value[field]
      delete value[field]
    }
    return value
  }) as T
}

async function refresh(): Promise<void> {
  if (localStorage.getItem(signedOutKey)) throw new ApiError(401, 'ACCESS_REQUIRED')
  if (refreshFlight) return refreshFlight
  if (!navigator.locks) throw new ApiError(401, 'ACCESS_REQUIRED')
  const generation = sessionGeneration
  refreshFlight = navigator.locks.request('rose-wallet-refresh', async () => {
    if (generation !== sessionGeneration || localStorage.getItem(signedOutKey)) {
      throw new ApiError(401, 'ACCESS_REQUIRED')
    }
    const result = await request<{ accessToken: string }>('/auth/refresh', { method: 'POST' })
    if (generation !== sessionGeneration || localStorage.getItem(signedOutKey)) {
      throw new ApiError(401, 'ACCESS_REQUIRED')
    }
    token = result.accessToken
  }).then(() => undefined).catch(error => {
    token = undefined
    if (error instanceof ApiError && error.status === 401) window.dispatchEvent(new Event('wallet:logout'))
    throw error
  }).finally(() => { refreshFlight = undefined })
  return refreshFlight
}

async function authorized<T>(path: string, options?: RequestInit): Promise<T> {
  if (localStorage.getItem(signedOutKey)) throw new ApiError(401, 'ACCESS_REQUIRED')
  if (!token) await refresh()
  const attempted = token
  try {
    return await request<T>(path, options, true)
  } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 401
      || !['ACCESS_REQUIRED', 'ACCESS_INVALID'].includes(error.code)) throw error
    if (!token || token === attempted) {
      token = undefined
      await refresh()
    }
    return request<T>(path, options, true)
  }
}

const body = (value: object): RequestInit => ({
  method: 'POST',
  body: JSON.stringify(usesPaisaFields
    ? Object.fromEntries(Object.entries(value).map(([key, field]) => [key.replace(/MinorUnits$/, 'Paisa'), field]))
    : value),
})

export const api = {
  register: (name: string, pin: string) => request<Challenge>('/auth/register', body({ name, pin })),
  verify: (challengeId: string, otp: string) => request<void>('/auth/otp/verify', body({ challengeId, otp })),
  async login(phone: string, pin: string) {
    const signIn = async () => {
      const session = await request<{ accessToken: string }>('/auth/login', body({ phone, pin }))
      token = session.accessToken
      localStorage.removeItem(signedOutKey)
    }
    if (navigator.locks) await navigator.locks.request('rose-wallet-refresh', signIn)
    else await signIn()
  },
  signOutPending: () => localStorage.getItem(signedOutKey) === 'pending',
  async logout() {
    sessionGeneration++
    token = undefined
    localStorage.setItem(signedOutKey, 'pending')
    channel?.postMessage('logout')
    const revoke = async () => {
      if (!localStorage.getItem(signedOutKey)) return
      await request<void>('/auth/logout', { method: 'POST' })
      localStorage.setItem(signedOutKey, 'complete')
      window.dispatchEvent(new Event('wallet:logout-complete'))
    }
    if (navigator.locks) await navigator.locks.request('rose-wallet-refresh', revoke)
    else await revoke()
  },
  me: () => authorized<Profile>('/me'),
  history: (type?: string, cursor?: string) => {
    const params = new URLSearchParams()
    if (type) params.set('type', type)
    if (cursor) params.set('cursor', cursor)
    return authorized<Page>('/transactions?' + params.toString())
  },
  detail: (id: string) => authorized<Entry>('/transactions/' + encodeURIComponent(id)),
  notifications: () => authorized<Notice[]>('/notifications'),
  quote: (amountMinorUnits: number, months: number) => authorized<LoanQuote>('/loans/quote', body({ amountMinorUnits, months })),
  loanEligibility: () => authorized<LoanEligibility>('/loans/eligibility'),
  loanStatus: (id: string) => authorized<LoanStatus>('/loans/' + encodeURIComponent(id)),
  borrow: (amountMinorUnits: number, months: number, pin: string, key: string) =>
    authorized<Receipt & { loanId: string }>('/loans', {
      ...body({ amountMinorUnits, months, pin }), headers: { 'Idempotency-Key': key },
    }),
  repay: (id: string, details: { amountMinorUnits: number } | { mode: 'PAYOFF'; maximumMinorUnits: number },
    pin: string, key: string) => authorized<Receipt>('/loans/' + encodeURIComponent(id) + '/payments', {
    ...body({ ...details, pin }), headers: { 'Idempotency-Key': key },
  }),
  operation: (key: string) => authorized<Receipt | undefined>('/operations/' + encodeURIComponent(key)),
  recipient: (recipientPhone: string) =>
    authorized<{ label: string }>('/transfers/recipient', body({ recipientPhone })),
  send: (recipientPhone: string, amountMinorUnits: number, key: string, pin: string) =>
    authorized<Receipt>('/transfers', { ...body({ recipientPhone, amountMinorUnits, pin }), headers: { 'Idempotency-Key': key } }),
  fund: (amountMinorUnits: number, key: string) =>
    authorized<Receipt>('/dev/faucet', { ...body({ amountMinorUnits }), headers: { 'Idempotency-Key': key } }),
}
