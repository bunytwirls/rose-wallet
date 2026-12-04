import http from 'k6/http'
import { check } from 'k6'
import { Counter } from 'k6/metrics'
import exec from 'k6/execution'

const origin = __ENV.WALLET_ORIGIN
const fixtures = JSON.parse(open(__ENV.WALLET_LOAD_FIXTURES || './fixtures.local.json'))
const scenario = __ENV.WALLET_LOAD_SCENARIO || 'transfers'
const rate = Number(__ENV.WALLET_LOAD_RATE || 210)
const committed = new Counter('committed_transfers')
if (!origin || fixtures.length < 2 || !['transfers', 'history'].includes(scenario)) {
  throw new Error('Configure the demo origin, scenario, and at least two load fixtures.')
}

export const options = {
  scenarios: {
    warmup: {
      executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: '2m',
      preAllocatedVUs: 70, maxVUs: 300, tags: { stage: 'warmup' },
    },
    measured: {
      executor: 'constant-arrival-rate', rate, timeUnit: '1s', startTime: '2m', duration: '10m',
      preAllocatedVUs: 70, maxVUs: 300, tags: { stage: 'measured' },
    },
  },
  thresholds: {
    'http_req_duration{stage:measured,expected_response:true}': [scenario === 'history' ? 'p(95)<150' : 'p(95)<300'],
    'http_req_failed{stage:measured}': ['rate<0.005'],
    'dropped_iterations{stage:measured}': ['count<' + Math.ceil(rate * 600 * 0.005)],
    ...(scenario === 'transfers' ? { 'committed_transfers{stage:measured}': ['count>=120000'] } : {}),
  },
}

export default function () {
  const index = exec.scenario.iterationInTest % fixtures.length
  const caller = fixtures[index]
  const params = { headers: { Authorization: 'Bearer ' + caller.token } }
  if (scenario === 'history') {
    const history = http.get(origin + '/api/v1/transactions?type=TRANSFER', params)
    check(history, { 'history read': response => response.status === 200 })
    return
  }
  params.headers['Content-Type'] = 'application/json'
  params.headers['Idempotency-Key'] = crypto.randomUUID()
  const recipient = fixtures[(index + 1) % fixtures.length]
  const response = http.post(origin + '/api/v1/transfers', JSON.stringify({
    recipientPhone: recipient.phone, amountMinorUnits: 1,
  }), params)
  const success = check(response, { committed: result => result.status === 201 })
  if (success) committed.add(1)
}
