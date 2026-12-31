import { renderToStaticMarkup } from "react-dom/server";
import { expect, it } from "vitest";
import { AppSignIn } from "./AppSignIn";

const draw = (family: string) => renderToStaticMarkup(<AppSignIn name="River" family={family} server="https://books.example" />);

it("spells out the child's own sign-in, family included", () => {
  expect(draw("The Oaks")).toContain("<dd>River@The Oaks</dd>");
  expect(draw("The Oaks")).toContain("<dd>https://books.example</dd>");
});

it("leaves out a family name the server could not split off again", () => {
  expect(draw("Oaks@Home")).toContain("<dd>River</dd>");
});
