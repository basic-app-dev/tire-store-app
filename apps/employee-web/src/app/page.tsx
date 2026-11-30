const EMPLOYEE_MODULES = [
  {
    title: 'Store Administration',
    description: 'Branch profiles, operating hours, IANA timezones, holidays, and emergency closures.',
    owner: 'store-management (:8098)',
  },
  {
    title: 'Catalog & Branch Inventory',
    description: 'Product/service definitions, branch ATP balances, and audited stock adjustments.',
    owner: 'automotive-product (:8092)',
  },
  {
    title: 'Appointment & Bay Operations',
    description: 'Check-in, bay schedule grid, no-show resolution, and operational exceptions.',
    owner: 'store-management (:8098)',
  },
  {
    title: 'Work Orders & Assignments',
    description: 'Manager employee assignments, service progress monitoring, and pickup PIN verification.',
    owner: 'automotive-operations (:8091)',
  },
  {
    title: 'Role & Store Access Governance',
    description: 'Store-scoped RBAC for shop_worker, store_manager, and super_admin roles.',
    owner: 'identity-access (:8096)',
  },
  {
    title: 'Operational Reporting',
    description: 'Branch fulfillment, appointment throughput, and reconciliation monitoring.',
    owner: 'Backend APIs via APISIX',
  },
];

export default function EmployeePortalHomePage() {
  return (
    <main className="mx-auto max-w-5xl px-6 py-12">
      <div className="mb-8 rounded-xl border border-amber-500/30 bg-slate-900/90 p-6">
        <div className="mb-2 flex flex-wrap items-center gap-3">
          <span className="rounded-full bg-amber-500/20 px-3 py-1 text-xs font-semibold uppercase tracking-wider text-amber-300">
            Employee &amp; Manager Portal
          </span>
          <span className="rounded-full bg-slate-800 px-3 py-1 text-xs font-mono text-slate-300">
            @tire-store/employee-web · Port 3001
          </span>
        </div>
        <h1 className="text-3xl font-bold tracking-tight text-white">
          CarZoneAuto — Employee Operations
        </h1>
        <p className="mt-2 text-sm text-slate-300">
          Independent employee, store manager, and administrator web application. All authorization,
          store scoping, and domain state transitions are enforced by the 7-microservice backend via
          Apache APISIX and Keycloak OIDC.
        </p>
      </div>

      <section className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        {EMPLOYEE_MODULES.map((mod) => (
          <article
            key={mod.title}
            className="rounded-lg border border-slate-800 bg-slate-900/60 p-5"
          >
            <h2 className="text-base font-semibold text-white">{mod.title}</h2>
            <p className="mt-1.5 text-sm text-slate-400">{mod.description}</p>
            <p className="mt-3 text-xs font-mono text-amber-300/90">{mod.owner}</p>
          </article>
        ))}
      </section>
    </main>
  );
}
