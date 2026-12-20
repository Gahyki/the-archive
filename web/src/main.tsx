import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App.js";
import { takeSignInNotice } from "./auth.js";

const root = document.getElementById("root");
if (!root) {
  throw new Error("Missing #root.");
}

// Before the first render, so it is read once.
const notice = takeSignInNotice(window.location, window.history);

createRoot(root).render(
  <StrictMode>
    <App notice={notice} />
  </StrictMode>,
);
