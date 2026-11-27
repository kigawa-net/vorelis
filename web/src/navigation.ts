export function loginPath(returnTo: string) {
  return `/login?${new URLSearchParams({ returnTo })}`
}

export function visit(url: string) {
  window.location.assign(url)
}
