import type { ReactNode } from "react"

/** Page title with an optional Japanese description and right-aligned controls. */
export function PageHeading({ title, description, children }: {
  title: string
  description?: string
  children?: ReactNode
}) {
  return (
    <header className="page-heading">
      <div className="heading-copy">
        <h1>{title}</h1>
        {description && <p className="page-description">{description}</p>}
      </div>
      {children && <div className="heading-actions">{children}</div>}
    </header>
  )
}
