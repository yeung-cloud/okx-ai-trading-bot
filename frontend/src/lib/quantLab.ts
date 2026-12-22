export const periods = ['rolling', 'training', 'validation', 'outOfSample', 'recent'] as const;
export type Period = typeof periods[number];
export const stressPeriod = { rolling: 'stress', training: null, validation: 'validationStress',
  outOfSample: 'outOfSampleStress', recent: 'recentStress' } as const;
type Stress = Exclude<typeof stressPeriod[Period], null>;
type Counts = Record<'locked' | 'changed' | 'available' | 'gained30' | 'lost30'
  | `${'scored' | 'correct' | 'missing' | 'flat'}${15 | 30 | 60}`, number>;
type Outcome = { trades: number; wins: number; net: number };
type Sides<T> = { bySide: Record<string, T>; byOriginalSide: Record<string, T> };
type Portfolio = {
  trades: number; net: number; fees: number; slippage: number; funding: number;
  drawdownPct: number; sharpe: number | null; returnPct: number;
  unverifiedEntries: number; delayedExits: number; byRegime: Record<string, Outcome & Sides<Outcome>>;
};
export type LabGroup = {
  id: string; name: string; passedValidation?: boolean; coverage: { available: number; eligible: number };
} & ({ status: 'INSUFFICIENT_DATA'; reason: string; fixed: null; portfolio: null } | {
  status: 'EVALUATED'; fixed: Record<Period, Counts & { byRegime: Record<string, Counts & Sides<Counts>> }>;
  portfolio: Record<Period | Stress, Portfolio>;
});
export type LabReport = {
  schema: 'quant-lab/v1'; status: 'BLOCKED'; ordersEnabled: false; autoPromote: false;
  mode: 'OFFLINE_RESEARCH'; universe: string[]; groups: LabGroup[]; ablations: LabGroup[]; reasons: string[];
  audit: { rolling: {locked: number}; recent: {locked: number};
    reproduction: Record<'rolling' | 'stress' | 'recent', {matched: number; mismatches: number}> };
};

type Row = Record<string, unknown>;
function object(v: unknown): v is Row { return !!v && typeof v === 'object' && !Array.isArray(v); }
function text(v: unknown): v is string { return typeof v === 'string' && v.length > 0 && v.length <= 512; }
function count(v: unknown): v is number { return typeof v === 'number' && Number.isSafeInteger(v) && v >= 0; }
function validCounts(v: unknown) {
  if (!object(v) || !count(v.locked) || !count(v.changed) || v.changed > v.locked
    || !count(v.available) || v.available > v.locked || !count(v.gained30) || !count(v.lost30)) return false;
  return [15, 30, 60].every(n => {
    const a = v['correct'+n], b = v['scored'+n], c = v['flat'+n], d = v['missing'+n];
    return count(a) && count(b) && a <= b && count(c) && count(d) && b + c + d === v.locked;
  });
}
function outcome(v: unknown) {
  return object(v) && count(v.trades) && count(v.wins) && v.wins <= v.trades && Number.isFinite(v.net);
}
function slices(v: unknown, check: (item: unknown) => boolean) {
  return object(v) && Object.keys(v).length <= 12 && Object.values(v).every(slice => object(slice) && check(slice)
    && [slice.bySide, slice.byOriginalSide].every(group => object(group) && Object.keys(group).length <= 2
      && Object.values(group).every(check)));
}
function validPortfolio(v: unknown) {
  return object(v) && count(v.trades) && count(v.delayedExits) && count(v.unverifiedEntries)
    && [v.net, v.fees, v.slippage, v.funding, v.drawdownPct, v.returnPct].every(Number.isFinite)
    && (v.sharpe === null || Number.isFinite(v.sharpe)) && slices(v.byRegime, outcome);
}
function group(v: unknown, rolling: number, recent: number) {
  if (!object(v) || !text(v.id) || !text(v.name) || !object(v.coverage) || !count(v.coverage.available)
    || !count(v.coverage.eligible) || v.coverage.available > v.coverage.eligible
    || (v.passedValidation !== undefined && typeof v.passedValidation !== 'boolean')) return false;
  const { fixed, portfolio } = v;
  if (v.status === 'INSUFFICIENT_DATA') return text(v.reason) && fixed === null && portfolio === null;
  if (v.status !== 'EVALUATED' || !object(fixed) || !object(portfolio)) return false;
  return periods.every(key => {
    const f = fixed[key], stress = stressPeriod[key];
    return object(f) && validCounts(f) && slices(f.byRegime, validCounts) && validPortfolio(portfolio[key])
      && (stress === null || validPortfolio(portfolio[stress]))
      && (key !== 'rolling' || f.locked === rolling) && (key !== 'recent' || f.locked === recent);
  });
}

const countFields:(keyof Counts)[] = ['locked','changed','available','gained30','lost30',
  'correct15','scored15','flat15','missing15','correct30','scored30','flat30','missing30',
  'correct60','scored60','flat60','missing60'];
function partition(total:Counts, pieces:Counts[]) {
  return countFields.every(k=>total[k]===pieces.reduce((sum,g)=>sum+g[k],0));
}
type Evaluated = Extract<LabGroup,{status:'EVALUATED'}>;
function samePopulation(row:Counts, base:Counts) {
  return row.locked === base.locked && row.gained30 + row.lost30 <= row.changed
    && row.correct30 - base.correct30 === row.gained30 - row.lost30
    && ([15,30,60] as const).every(n => row[`scored${n}`] === base[`scored${n}`]
      && row[`flat${n}`] === base[`flat${n}`] && row[`missing${n}`] === base[`missing${n}`]);
}

function comparableSides(r:Counts & Sides<Counts>, a:Counts & Sides<Counts>) {
  const original = r.byOriginalSide, modeled = r.bySide;
  if (!partition(r,Object.values(modeled)) || !partition(r,Object.values(original))
    || Object.keys(original).length !== Object.keys(a.byOriginalSide).length
    || ![...Object.keys(original),...Object.keys(modeled)].every(k => k === 'long' || k === 'short')) return false;
  return ['long','short'].every(side => {
    const fixed = original[side], before = a.byOriginalSide[side], after = modeled[side];
    const incoming = original[side === 'long' ? 'short' : 'long']?.changed ?? 0;
    if (Boolean(fixed) !== Boolean(before) || (fixed && !samePopulation(fixed,before))) return false;
    if (!r.changed && fixed && (!after || !countFields.every(k => fixed[k] === after[k]))) return false;
    return (after?.changed ?? 0) === incoming
      && (after?.locked ?? 0) === (fixed?.locked ?? 0) - (fixed?.changed ?? 0) + incoming;
  });
}

function sameOpportunities(group:LabGroup, base:Evaluated) {
  if (group.status !== 'EVALUATED') return true;
  const f = group.fixed;
  return partition(f.rolling,[f.training,f.validation,f.outOfSample]) && periods.every(k => {
    const row=f[k], a=base.fixed[k];
    return samePopulation(row,a) && (group.id !== 'A' || row.changed === 0)
      && partition(row,Object.values(row.byRegime))
      && Object.keys(row.byRegime).length === Object.keys(a.byRegime).length
      && Object.entries(row.byRegime).every(([name,r]) => {
        if (!Object.prototype.hasOwnProperty.call(a.byRegime,name)) return false;
        const reference = a.byRegime[name];
        return samePopulation(r,reference) && comparableSides(r,reference);
      });
  });
}

// File content is untrusted display data. A report cannot change fund settings or grant trading access.
export function isLabReport(v: unknown): v is LabReport {
  if (!object(v) || v.schema !== 'quant-lab/v1' || v.status !== 'BLOCKED' || v.mode !== 'OFFLINE_RESEARCH'
    || v.ordersEnabled !== false || v.autoPromote !== false || !Array.isArray(v.groups) || v.groups.length !== 8
    || !Array.isArray(v.ablations) || v.ablations.length > 12 || !Array.isArray(v.reasons) || v.reasons.length > 50
    || !v.reasons.every(text) || !Array.isArray(v.universe) || !v.universe.every(text) || v.universe.length > 2000
    || !object(v.audit) || !object(v.audit.rolling) || !object(v.audit.recent)) return false;
  const rolling = v.audit.rolling.locked, recent = v.audit.recent.locked, checks = v.audit.reproduction;
  const all = [...v.groups, ...v.ablations];
  if (!count(rolling) || !count(recent) || !object(checks) || !all.every(g => group(g, rolling, recent))
    || new Set(all.map(g=>g.id)).size !== all.length
    || !v.groups.every((g,i)=>g.id === 'ABCDEFGH'[i])) return false;
  const baseline = v.groups[0] as LabGroup;
  return baseline.status === 'EVALUATED' && all.every(g=>sameOpportunities(g,baseline))
    && (['rolling','stress','recent'] as const).every(k => {
    const r = checks[k];
    return object(r) && r.mismatches === 0 && r.matched === baseline.portfolio[k].trades
      && (k === 'stress' || r.matched === (k === 'rolling' ? rolling : recent));
  });
}
