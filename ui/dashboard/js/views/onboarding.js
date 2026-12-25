// Hospital onboarding: public sign-up, the hospital's onboarding page (email code, KYC) and the pieces
// operations use to review KYC. The rules live in merchant-service; these screens only show them.
import { api, get, auth, ApiError } from '../api.js';
import {
  h, clear, dateTime, humanize, badge, button, spinner, errorBox, fields, card, copyButton, toast, formDialog,
  confirmDialog, emptyState,
} from '../ui.js';
import { pageHeader } from '../router.js';

const STEP_LABELS = {
  REGISTERED: 'Registered',
  EMAIL_VERIFIED: 'Email verified',
  KYC_SUBMITTED: 'KYC submitted',
  BANK_ACCOUNT_VERIFIED: 'Bank account verified',
  KYC_APPROVED: 'KYC approved by HPG',
  ACTIVE: 'Live: taking payments',
};
const WAITING_ON = { MERCHANT: 'Your turn', OPERATIONS: 'Waiting for HPG operations', NOBODY: 'Done' };
const BUSINESS_TYPES = ['PRIVATE_LIMITED', 'PUBLIC_LIMITED', 'LLP', 'PARTNERSHIP', 'PROPRIETORSHIP',
  'TRUST_OR_SOCIETY', 'GOVERNMENT'];

/** Where local emails can be read. Only meaningful on a developer machine. */
function mailpitHint() {
  const local = ['localhost', '127.0.0.1'].includes(location.hostname);
  return h('p', { class: 'hint' }, 'Running HPG locally? Every email lands in Mailpit: ',
    local ? h('a', { href: `${location.protocol}//${location.hostname}:8025`, target: '_blank', rel: 'noopener' },
      'open the inbox (port 8025)') : 'port 8025 of the HPG host', '.');
}

/** The checklist both the hospital and operations see. */
export function checklist(p) {
  const current = p.nextStep;
  return h('ol', { class: 'steps' }, p.steps.map((s) => {
    const state = s.done ? 'done' : s.step === current ? 'current' : 'todo';
    return h('li', { class: `step step-${state}` },
      h('span', { class: 'step-mark', 'aria-hidden': 'true' }, s.done ? '✓' : ''),
      h('span', {}, STEP_LABELS[s.step] || humanize(s.step),
        h('span', { class: 'sr-only' }, state === 'done' ? ' (done)' : state === 'current' ? ' (next)' : '')));
  }));
}

function nextActionBox(p) {
  const tone = p.waitingOn === 'NOBODY' ? 'alert-good' : p.waitingOn === 'MERCHANT' ? 'alert-warn' : '';
  return h('div', { class: `alert ${tone}` }, h('strong', {}, WAITING_ON[p.waitingOn] || p.waitingOn), h('p', {}, p.nextAction));
}

/** KYC details as fields; the bank check result is the part reviewers look at first. */
export function kycFields(k) {
  const bank = k.bankAccount;
  return [
    fields([
      ['KYC status', badge(k.status)],
      ['Business type', humanize(k.businessType)],
      ['PAN', h('code', {}, k.pan)],
      ['GSTIN', k.gstin ? h('code', {}, k.gstin) : 'Not given'],
      ['Registration no.', k.registrationNumber],
      ['Authorised signatory', `${k.authorisedSignatory.name}, ${k.authorisedSignatory.designation}`],
      ['Submitted', dateTime(k.submittedAt)],
      k.reviewedAt && ['Reviewed', `${dateTime(k.reviewedAt)}${k.reviewedBy ? ` by ${k.reviewedBy}` : ''}`],
      k.reviewNote && ['Reviewer\'s note', k.reviewNote],
    ]),
    h('h3', {}, 'Bank account (₹1 penny-drop check)'),
    fields([
      ['Result', badge(bank.check.status)],
      ['Account', `${bank.accountNumber} · ${bank.ifsc}`],
      ['Holder (as typed)', bank.accountHolderName],
      ['Holder (bank says)', bank.check.registeredName || '—'],
      ['Bank message', bank.check.message],
      ['Check reference', h('code', {}, bank.check.reference)],
    ]),
  ];
}

// ============================================================ Public sign-up
/** "Register your hospital": the public sign-up page, shown before signing in. */
export function registerPage(root) {
  const errors = h('div', { 'aria-live': 'polite' });
  const input = (name, label, attrs = {}) => h('div', { class: 'field' },
    h('label', { for: `r-${name}` }, label, attrs.required === false ? h('span', { class: 'muted' }, ' (optional)') : ''),
    h('input', { id: `r-${name}`, name, required: attrs.required !== false, autocomplete: 'off', ...attrs }),
    attrs.hint && h('p', { class: 'hint' }, attrs.hint));
  const form = h('form', { class: 'form' },
    input('legalName', 'Legal name', { maxlength: 200, placeholder: 'City Hospital Pvt Ltd',
      hint: 'Exactly as on the registration certificate. The bank account must be in this name.' }),
    input('displayName', 'Name patients see', { maxlength: 100, placeholder: 'City Hospital' }),
    input('contactEmail', 'Work email', { type: 'email', maxlength: 254, placeholder: 'billing@cityhospital.in',
      hint: 'We email a 6-digit code to verify it.' }),
    input('contactPhone', 'Phone', { required: false, type: 'tel', pattern: '\\+?[0-9]{10,15}', placeholder: '+919800001234' }),
    errors,
    button('Create account', null, { variant: 'primary', type: 'submit' }));
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!form.reportValidity()) return;
    const submit = form.querySelector('button[type=submit]');
    submit.disabled = true;
    clear(errors);
    const body = Object.fromEntries(['legalName', 'displayName', 'contactEmail', 'contactPhone']
      .map((k) => [k, form.elements[k].value.trim() || null]));
    try {
      const res = await fetch('/api/v1/merchants', {
        method: 'POST', headers: { 'Content-Type': 'application/json', 'Accept': 'application/json' }, body: JSON.stringify(body),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new ApiError(res.status, data);
      showCredentials(root, data);
    } catch (err) {
      clear(errors, errorBox(err));
      submit.disabled = false;
    }
  });
  clear(root, h('main', { class: 'signin' }, h('div', { class: 'signin-card signin-wide' },
    brand('Register your hospital'),
    h('h1', {}, 'Start accepting payments'),
    h('ol', { class: 'muted small intro-steps' },
      h('li', {}, 'Create the account (you get API keys at once, to build your integration).'),
      h('li', {}, 'Verify your email with the code we send.'),
      h('li', {}, 'Submit KYC: business identity and the bank account for payouts.'),
      h('li', {}, 'HPG reviews it. Once approved you can take live payments.')),
    form,
    h('p', { class: 'small' }, 'Already registered? ', h('a', { href: '#/' }, 'Sign in')))));
  form.elements.legalName.focus();
}

function brand(sub) {
  return h('div', { class: 'brand' }, h('span', { class: 'brand-mark', 'aria-hidden': 'true' }, 'H'),
    h('div', {}, h('p', { class: 'brand-name' }, 'HPG'), h('p', { class: 'brand-sub' }, sub)));
}

/** Secrets are shown exactly once: make the hospital save them before continuing. */
function showCredentials(root, reg) {
  const saved = h('input', { type: 'checkbox', id: 'saved' });
  const errors = h('div', { 'aria-live': 'polite' });
  const go = button('Continue to onboarding', async () => {
    go.disabled = true;
    try {
      await auth.signIn(reg.apiKey.keyId, reg.apiKey.keySecret, 'MERCHANT');
      location.hash = '#/onboarding';
    } catch (err) { clear(errors, errorBox(err)); go.disabled = false; }
  }, { variant: 'primary', disabled: true });
  saved.addEventListener('change', () => { go.disabled = !saved.checked; });
  const secret = (label, value) => h('div', { class: 'field' }, h('span', { class: 'strong small' }, label),
    h('div', { class: 'secret-row' }, h('code', { class: 'secret' }, value), copyButton(value)));
  clear(root, h('main', { class: 'signin' }, h('div', { class: 'signin-card signin-wide' },
    brand('Account created'),
    h('h1', {}, `Welcome, ${reg.merchant.displayName}`),
    h('div', { class: 'alert alert-warn' }, h('strong', {}, 'Save these now'),
      h('p', {}, 'The secrets are shown only once. HPG stores only a hash and cannot show them again.')),
    secret('API key ID (your sign-in name)', reg.apiKey.keyId),
    secret('API key secret', reg.apiKey.keySecret),
    secret('Webhook signing secret', reg.webhookSecret),
    h('p', { class: 'small' }, `We emailed a 6-digit code to ${reg.emailVerification.sentTo}. `
      + 'It works for 10 minutes; you can ask for a new one on the next screen.'),
    h('label', { class: 'check' }, saved, 'I have saved the key ID and both secrets'),
    errors,
    go)));
}

// ============================================================ Hospital: onboarding page
export async function onboarding(main) {
  clear(main, pageHeader('Onboarding', 'Finish these steps to take live payments.'), spinner());
  const [p, kyc] = await Promise.all([
    get('/api/v1/merchants/me/onboarding'),
    get('/api/v1/merchants/me/kyc').catch((e) => (e.status === 404 ? null : Promise.reject(e))),
  ]);
  const me = await get('/api/v1/merchants/me');
  const reload = () => onboarding(main);
  const pending = p.status === 'PENDING_ACTIVATION';

  const sections = [];
  if (!p.emailVerified) sections.push(emailCard(me, reload));
  if (p.emailVerified && pending) sections.push(kycCard(me, kyc, p, reload));
  if (!pending && kyc) sections.push(card('Your KYC', ...kycFields(kyc)));
  if (p.status === 'ACTIVE') {
    sections.unshift(h('div', { class: 'alert alert-good' }, h('strong', {}, 'You are live'),
      h('p', {}, 'Create payments from the Overview page or through the API. ', h('a', { href: '#/payments' }, 'Payments →'))));
  }
  clear(main,
    pageHeader('Onboarding', 'Finish these steps to take live payments.'),
    h('div', { class: 'onboarding' },
      card('Progress', checklist(p), nextActionBox(p)),
      h('div', { class: 'stack' }, sections)));
}

function emailCard(me, reload) {
  const errors = h('div', { 'aria-live': 'polite' });
  const code = h('input', { id: 'code', name: 'code', inputmode: 'numeric', pattern: '[0-9]{6}', maxlength: 6, required: true,
    autocomplete: 'one-time-code', placeholder: '123456', class: 'code-input' });
  const form = h('form', { class: 'form' },
    h('div', { class: 'field' }, h('label', { for: 'code' }, '6-digit code'), code,
      h('p', { class: 'hint' }, `Sent to ${me.contactEmail}. It works for 10 minutes; 5 wrong tries lock it.`)),
    errors,
    h('div', { class: 'form-actions form-actions-start' },
      button('Verify email', null, { variant: 'primary', type: 'submit' }),
      button('Email me a new code', async (e) => {
        e.target.disabled = true;
        clear(errors);
        try {
          const { data } = await api('/api/v1/merchants/me/email-verification', { method: 'POST' });
          toast(`New code sent to ${data.sentTo}`);
        } catch (err) { clear(errors, errorBox(err)); }
        e.target.disabled = false;
      }, { variant: 'ghost' })),
    mailpitHint());
  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!form.reportValidity()) return;
    clear(errors);
    try {
      await api('/api/v1/merchants/me/email-verification/confirm', { method: 'POST', body: { code: code.value.trim() } });
      toast('Email verified');
      reload();
    } catch (err) { clear(errors, errorBox(err)); code.select(); }
  });
  setTimeout(() => code.focus());
  return card('Step 1 · Verify your email', form);
}

function kycCard(me, kyc, p, reload) {
  const canEdit = !kyc || kyc.status !== 'APPROVED';
  const label = !kyc ? 'Fill in KYC' : 'Correct and resubmit';
  const intro = !kyc
    ? h('p', {}, 'Tell us who the hospital is and where payouts should go. We check the bank account at once by '
      + 'sending ₹1 to it; then HPG operations review the details.')
    : kyc.status === 'REJECTED'
      ? h('div', { class: 'alert alert-error' }, h('strong', {}, 'Not approved'), h('p', {}, kyc.reviewNote))
      : p.bankAccountCheck && p.bankAccountCheck !== 'VERIFIED'
        ? h('div', { class: 'alert alert-error' }, h('strong', {}, 'Bank account check failed'), h('p', {}, kyc.bankAccount.check.message))
        : h('p', { class: 'muted' }, 'Submitted. You can still correct it until it is approved.');
  return card('Step 2 · KYC (know your customer)',
    intro,
    kyc && h('div', { class: 'stack' }, ...kycFields(kyc)),
    canEdit && h('div', { class: 'actions' }, button(label, () => kycDialog(me, kyc, reload), { variant: kyc ? 'secondary' : 'primary' })),
    h('p', { class: 'hint' }, 'Local simulator: account numbers ending 0000 do not exist; ending 1111 belong to someone else.'));
}

function kycDialog(me, kyc, reload) {
  formDialog('KYC details', [
    { name: 'businessType', label: 'Business type', type: 'select', required: true,
      options: BUSINESS_TYPES.map((t) => [t, humanize(t)]), value: kyc?.businessType || 'PRIVATE_LIMITED' },
    { name: 'pan', label: 'Business PAN', required: true, maxlength: 10, pattern: '[A-Za-z]{5}[0-9]{4}[A-Za-z]',
      placeholder: 'AAACH1234K', hint: '10 characters: 5 letters, 4 digits, 1 letter.' },
    { name: 'gstin', label: 'GSTIN', maxlength: 15, placeholder: '29AAACH1234K1Z5',
      hint: 'Optional. Characters 3–12 must be the PAN above.' },
    { name: 'registrationNumber', label: 'Hospital registration number', required: true, maxlength: 50,
      value: kyc?.registrationNumber, placeholder: 'KA/BLR/CE/2019/0042',
      hint: 'Clinical establishment registration from the state health authority.' },
    { name: 'signatoryName', label: 'Authorised signatory', required: true, maxlength: 100,
      value: kyc?.authorisedSignatory.name, placeholder: 'Dr. Asha Rao' },
    { name: 'signatoryDesignation', label: 'Designation', required: true, maxlength: 100,
      value: kyc?.authorisedSignatory.designation, placeholder: 'Director' },
    { name: 'accountHolderName', label: 'Bank account holder name', required: true, maxlength: 200,
      value: kyc?.bankAccount.accountHolderName || me.legalName.toUpperCase(),
      hint: `Must be the hospital itself: ${me.legalName}.` },
    { name: 'accountNumber', label: 'Account number', required: true, pattern: '[0-9]{9,18}', inputmode: 'numeric',
      placeholder: '50100012345678' },
    { name: 'accountNumberAgain', label: 'Account number again', required: true, pattern: '[0-9]{9,18}', inputmode: 'numeric' },
    { name: 'ifsc', label: 'IFSC', required: true, maxlength: 11, pattern: '[A-Za-z]{4}0[A-Za-z0-9]{6}',
      value: kyc?.bankAccount.ifsc, placeholder: 'HDFC0001234' },
  ], async (v) => {
    if (v.accountNumber !== v.accountNumberAgain) throw new Error('The two account numbers are different.');
    const { data } = await api('/api/v1/merchants/me/kyc', { method: 'PUT', body: {
      businessType: v.businessType, pan: v.pan, gstin: v.gstin, registrationNumber: v.registrationNumber,
      authorisedSignatory: { name: v.signatoryName, designation: v.signatoryDesignation },
      bankAccount: { accountHolderName: v.accountHolderName, accountNumber: v.accountNumber, ifsc: v.ifsc },
    } });
    const check = data.bankAccount.check;
    toast(check.status === 'VERIFIED' ? 'KYC submitted. Bank account verified.' : `KYC saved, but the bank check says: ${humanize(check.status)}`,
      check.status === 'VERIFIED' ? 'good' : 'bad');
    reload();
  }, { submitLabel: 'Submit KYC', intro: 'PAN, GSTIN and the account number are stored encrypted. You have to type '
    + 'PAN, GSTIN and the account number again when you resubmit.' });
}

/** Small banner for the hospital overview while onboarding is not finished. */
export async function pendingBanner() {
  try {
    const p = await get('/api/v1/merchants/me/onboarding');
    if (p.status !== 'PENDING_ACTIVATION') return null;
    return h('div', { class: 'alert alert-warn' }, h('strong', {}, 'Finish onboarding to take live payments'),
      h('p', {}, p.nextAction, ' ', h('a', { href: '#/onboarding' }, 'Continue →')));
  } catch { return null; }
}

// ============================================================ Operations: review
/** Onboarding + KYC section of the operations hospital drawer, with approve / reject. */
export async function opsReviewSection(id, ctx, onChange) {
  const [p, kyc] = await Promise.all([
    get(`/api/v1/admin/merchants/${id}/onboarding`),
    get(`/api/v1/admin/merchants/${id}/kyc`).catch((e) => (e.status === 404 ? null : Promise.reject(e))),
  ]);
  const decide = (action, label, message, danger) => button(label, () => confirmDialog(label, message, async (v) => {
    const { data } = await api(`/api/v1/admin/merchants/${id}/kyc/${action}`, { method: 'POST', body: { reason: v.reason } });
    toast(action === 'approve' ? `${data.displayName} approved and activated` : `KYC sent back to ${data.displayName}`);
    ctx.refresh(); onChange?.();
  }, { confirmLabel: label, danger, reason: action === 'approve' ? 'Note (audited and emailed)' : 'What must the hospital fix? (emailed to them)' }),
  { variant: danger ? 'danger' : 'primary', disabled: action === 'approve' && kyc?.bankAccount.check.status !== 'VERIFIED',
    title: action === 'approve' && kyc?.bankAccount.check.status !== 'VERIFIED' ? 'The bank account check did not pass' : undefined });
  return h('div', { class: 'stack' },
    h('h3', {}, 'Onboarding'),
    checklist(p),
    nextActionBox(p),
    kyc?.status === 'SUBMITTED' && h('div', { class: 'actions' },
      decide('approve', 'Approve KYC and activate', 'The hospital becomes ACTIVE and can take payments within seconds.', false),
      decide('reject', 'Reject KYC', 'The hospital stays pending, is emailed your note, and can correct and resubmit.', true)),
    h('h3', {}, 'KYC'),
    kyc ? h('div', { class: 'stack' }, ...kycFields(kyc)) : emptyState('No KYC submitted yet.',
      p.emailVerified ? 'The hospital has verified its email but not submitted KYC.' : 'The hospital has not verified its email yet.'));
}
