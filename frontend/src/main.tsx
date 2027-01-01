import { createRoot } from "react-dom/client";
import { App } from "./app/App";
import { registerServiceWorker } from "./offline/sw";
import { startTheme } from "./lib/theme";
import "./styles.css";

startTheme(); // the head script has usually set it already; this also follows the device's light/dark switch
createRoot(document.getElementById("root")!).render(<App />);
registerServiceWorker();
