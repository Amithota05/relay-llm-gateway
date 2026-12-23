import http from 'k6/http';
import { Trend, Counter } from 'k6/metrics';
import exec from 'k6/execution';

const l1 = new Trend('exact_ms', true);
const l2 = new Trend('semantic_ms', true);
const overhead = new Trend('overhead_ms', true);
const errors = new Counter('unexpected_response');
const serverErrors = new Counter('server_errors');
export const options = {
  scenarios: { load: { executor: 'constant-arrival-rate', rate: 50, timeUnit: '1s', duration: '60s',
                       preAllocatedVUs: 40, maxVUs: 80, gracefulStop: '5s' } },
  thresholds: { exact_ms: ['p(95)<10'], semantic_ms: ['p(95)<50'], overhead_ms: ['p(95)<15'],
                unexpected_response: ['count==0'], server_errors: ['count==0'], dropped_iterations: ['count==0'] }
};
export default function () {
  const i = exec.scenario.iterationInTest;
  const kind = i%20<5 ? 'L1' : i%20<12 ? 'L2' : 'MISS';
  const prompt = kind==='L1' ? 'How do I rotate my API key?' :
                 kind==='L2' ? 'How can I rotate my API key?' : 'Get order details for invoice '+i;
  const body = {model:'gpt-4o-mini',messages:[{role:'user',content:prompt}],temperature:kind==='MISS'?0.7:0};
  const r = http.post(__ENV.GATEWAY || 'http://127.0.0.1:8080/v1/chat/completions',JSON.stringify(body),
    {headers:{Authorization:'Bearer sk-test-only-load','Content-Type':'application/json','Cache-Control':'only-lookup'},timeout:'3s'});
  if (r.headers['X-Gateway-Cache']!==kind && r.headers['X-Gateway-Cache']!=='L1')
    console.warn(JSON.stringify({i,kind,status:r.status,actual:r.headers['X-Gateway-Cache'],score:r.headers['X-Eval-Score'],duration:r.timings.duration}));
  serverErrors.add(r.status>=500?1:0);
  errors.add(r.status!==200 || r.headers['X-Gateway-Cache']!==kind ||
             (kind==='MISS'&&r.headers['X-Gateway-Provider']!=='primary')?1:0);
  const ms=r.timings.duration;
  if (kind==='L1') l1.add(ms);
  else if (kind==='L2') l2.add(ms);
  else overhead.add(ms-400);
}
export function handleSummary(data) {
  const values={};
  for (const name of ['exact_ms','semantic_ms','overhead_ms']) values[name]=data.metrics[name].values['p(95)'];
  for (const name of ['server_errors','unexpected_response','dropped_iterations','http_reqs'])
    values[name]=data.metrics[name].values.count;
  return {stdout: JSON.stringify(values,null,2)+'\n','results/load.json':JSON.stringify(values,null,2)};
}
