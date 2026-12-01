import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { ChangeAccessKey } from "./ChangeAccessKey";
import { AccessGate } from "./AccessGate";
import "./styles.css";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    {new URLSearchParams(location.search).get("settings") === "access-key" ? (
      <ChangeAccessKey />
    ) : (
      <AccessGate />
    )}
  </StrictMode>,
);
