interface Props {
  /** The child's saved name. */
  name: string;
  family: string;
  /** This server's address. */
  server: string;
}

/** What to type into an Audiobookshelf app to sign in as a child. */
export function AppSignIn({ name, family, server }: Props) {
  // With the family it also works when a child in another family has the same name. The server splits at the last "@", so a family with one in its name can't be added.
  const username = family.includes("@") ? name : `${name}@${family}`;
  return (
    <>
      <span className="summary-hint">Lets {name} listen in an Audiobookshelf app, with only their allowed books. In the app, sign in with:</span>
      <dl className="app-signin">
        <dt>Server</dt>
        <dd>{server}</dd>
        <dt>Username</dt>
        <dd>{username}</dd>
        <dt>Password</dt>
        <dd>The app password you set here</dd>
      </dl>
    </>
  );
}
