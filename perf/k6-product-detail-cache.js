// Read-only comparison. Use the same seeded IDs, application build and hardware in all runs.
// CACHE_STATE=off|cold|hot; cold needs a distinct ID per iteration and keys cleared before the run.
// Set PREWARM=false for timed hot runs after warming the same IDs separately; setup requests otherwise enter k6 metrics.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';

const base = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const ids = (__ENV.PRODUCT_IDS || '').split(',').map(x => x.trim()).filter(Boolean);
const state = __ENV.CACHE_STATE || 'hot';
const requestTimeout = __ENV.REQUEST_TIMEOUT || '5s';
if (!ids.length || !['off', 'cold', 'hot'].includes(state)) {
  throw new Error('Set PRODUCT_IDS and CACHE_STATE=off|cold|hot');
}

export const options = {
  scenarios: {
    read: state === 'cold'
      ? { executor: 'shared-iterations', vus: Number(__ENV.VUS || 10), iterations: ids.length,
          maxDuration: __ENV.DURATION || '2m' }
      : { executor: 'constant-vus', vus: Number(__ENV.VUS || 10),
          duration: __ENV.DURATION || '30s' },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (state === 'hot' && __ENV.PREWARM !== 'false') {
    ids.forEach(id => http.get(`${base}/api/products/${id}`, { timeout: requestTimeout }));
  }
}

export default function () {
  const index = state === 'cold' ? exec.scenario.iterationInTest : Math.floor(Math.random() * ids.length);
  const response = http.get(`${base}/api/products/${ids[index % ids.length]}`, { timeout: requestTimeout });
  check(response, { 'detail 200': result => result.status === 200 });
}
