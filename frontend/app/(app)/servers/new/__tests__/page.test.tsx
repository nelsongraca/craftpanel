import {describe, it, expect, vi, beforeEach} from "vitest";
import {render, screen, waitFor} from "@testing-library/react";
import userEvent from "@testing-library/user-event";

vi.mock("@/lib/generated/sdk.gen", () => ({
    listNodes: vi.fn(),
    listNetworks: vi.fn(),
    createServer: vi.fn(),
    getServer: vi.fn(),
    cloneServer: vi.fn(),
}));

const mockAuth = vi.hoisted(() => ({
    useAuth: vi.fn(() => ({user: {permissions: ["server.create"]}})),
}));

const nav = vi.hoisted(() => ({params: new URLSearchParams()}));

vi.mock("next/navigation", () => ({
    useRouter: () => ({push: vi.fn(), replace: vi.fn(), back: vi.fn()}),
    usePathname: () => "/",
    useParams: () => ({}),
    useSearchParams: () => nav.params,
}));

vi.mock("@/lib/auth-context", () => ({
    useAuth: mockAuth.useAuth,
}));

import {listNodes, listNetworks, createServer, getServer, cloneServer} from "@/lib/generated/sdk.gen";
import type {NodeResponse, NetworkResponse, ServerResponse} from "@/lib/generated/types.gen";
import NewServerPage from "../page";
import {selectComboboxOption} from "@/lib/test-utils";

function node(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        id: "node-1",
        display_name: "Main Node",
        status: "ACTIVE",
        total_ram_mb: 32768,
        ...overrides,
    };
}

function network(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        id: "net-1",
        name: "Survival",
        description: null,
        server_count: 0,
        ...overrides,
    };
}

function deferred<T>(): {promise: Promise<T>; resolve: (v: T) => void} {
    let resolve!: (v: T) => void;
    const promise = new Promise<T>((r) => {
        resolve = r;
    });
    return {promise, resolve};
}

async function renderWith(
    mocks: {
        nodes?: Record<string, unknown>[];
        networks?: Record<string, unknown>[];
        mojangVersions?: string[];
        permissions?: string[];
    } = {},
) {
    const {
        nodes: ns = [node()],
        networks: nets = [],
        mojangVersions: vs = ["1.21.4", "1.21.3"],
        permissions: p = ["server.create"],
    } = mocks;

    mockAuth.useAuth.mockReturnValue({user: {permissions: p}});
    vi.mocked(listNodes).mockResolvedValue({data: ns as unknown as NodeResponse[]});
    vi.mocked(listNetworks).mockResolvedValue({data: nets as unknown as NetworkResponse[]});

    const mockFetch = vi.fn().mockResolvedValue({
        json: () =>
            Promise.resolve({
                versions: vs.map((id) => ({id, type: "release", releaseTime: "2026-01-01T00:00:00Z"})),
            }),
    });
    vi.stubGlobal("fetch", mockFetch);

    const ui = render(<NewServerPage />);
    await waitFor(() => expect(screen.queryByText(/loading/i)).toBeNull());
    return ui;
}

describe("NewServerPage", () => {
    beforeEach(() => {
        vi.clearAllMocks();
        vi.unstubAllGlobals();
        nav.params = new URLSearchParams();
    });

    it("shows permission denied when user lacks server.create", () => {
        mockAuth.useAuth.mockReturnValue({user: {permissions: []}});
        vi.mocked(listNodes).mockResolvedValue({data: undefined});
        vi.mocked(listNetworks).mockResolvedValue({data: undefined});
        const fetchMock = vi.fn().mockResolvedValue({json: () => Promise.resolve({versions: []})});
        vi.stubGlobal("fetch", fetchMock);
        render(<NewServerPage />);
        expect(screen.getByText(/do not have permission/i)).toBeTruthy();
    });

    it("renders form fields", async () => {
        await renderWith();
        expect(screen.getByPlaceholderText("survival-1")).toBeTruthy();
        expect(screen.getByPlaceholderText("Survival SMP")).toBeTruthy();
        expect(screen.getByDisplayValue("2048")).toBeTruthy();
    });

    it("renders node options in select", async () => {
        await renderWith({nodes: [node({id: "n1", display_name: "Alpha"}), node({id: "n2", display_name: "Beta"})]});
        const user = userEvent.setup();
        const nodeSelect = screen.getByLabelText(/Node/);
        await user.click(nodeSelect);
        const opts = await screen.findAllByRole("option");
        const alphaOpt = opts.find((o) => o.textContent?.includes("Alpha"));
        const betaOpt = opts.find((o) => o.textContent?.includes("Beta"));
        expect(alphaOpt).toBeTruthy();
        expect(betaOpt).toBeTruthy();
    });

    it("creates server with correct body", async () => {
        vi.mocked(createServer).mockResolvedValue({
            data: {id: "new-srv"} as ServerResponse,
            error: undefined,
        });

        await renderWith({nodes: [node({id: "n1"})], networks: [network({id: "net-1"})]});

        await userEvent.setup().type(screen.getByPlaceholderText("survival-1"), "my-server");
        await userEvent.setup().click(screen.getByText("Create Server"));

        await waitFor(() => {
            expect(createServer).toHaveBeenCalledWith(
                expect.objectContaining({
                    body: expect.objectContaining({
                        name: "my-server",
                        server_type: "PAPER",
                        node_id: "n1",
                        memory_mb: 2048,
                    }),
                }),
            );
        });
    });

    it("submits TCP + UDP for a CUSTOM server's listen port", async () => {
        vi.mocked(createServer).mockResolvedValue({
            data: {id: "new-srv"} as ServerResponse,
            error: undefined,
        });

        await renderWith({nodes: [node({id: "n1"})]});
        const user = userEvent.setup();
        await selectComboboxOption(user, screen.getByLabelText(/Server Type/), "CUSTOM");
        await user.type(screen.getByPlaceholderText("survival-1"), "custom-srv");
        await user.type(screen.getByLabelText(/Custom Server Jar/), "/data/server.jar");
        await selectComboboxOption(user, screen.getByLabelText(/^Protocol$/), "TCP + UDP");
        await user.click(screen.getByText("Create Server"));

        await waitFor(() => {
            expect(createServer).toHaveBeenCalledWith(
                expect.objectContaining({
                    body: expect.objectContaining({
                        server_type: "CUSTOM",
                        container_protocol: "BOTH",
                    }),
                }),
            );
        });
    });

    it("shows error from API", async () => {
        vi.mocked(createServer).mockResolvedValue({
            data: undefined,
            error: {message: "Name taken"},
        });

        await renderWith();
        await userEvent.setup().type(screen.getByPlaceholderText("survival-1"), "test");
        await userEvent.setup().click(screen.getByText("Create Server"));

        await waitFor(() => {
            expect(screen.getByText("Name taken")).toBeTruthy();
        });
    });

    it("shows default error on exception", async () => {
        vi.mocked(createServer).mockRejectedValue(new Error("network error"));

        await renderWith();
        await userEvent.setup().type(screen.getByPlaceholderText("survival-1"), "test");
        await userEvent.setup().click(screen.getByText("Create Server"));

        await waitFor(() => {
            expect(screen.getByText("Failed to create server")).toBeTruthy();
        });
    });

    it("renders version dropdown with Mojang versions", async () => {
        await renderWith({mojangVersions: ["1.21.4", "1.21.3"]});
        const user = userEvent.setup();
        await waitFor(() => expect(screen.getByLabelText(/Minecraft Version/)).toBeInTheDocument());
        await user.click(screen.getByLabelText(/Minecraft Version/));
        expect(await screen.findByRole("option", {name: "1.21.4"})).toBeTruthy();
        expect(screen.getByRole("option", {name: "1.21.3"})).toBeTruthy();
    });

    it("shows text input when Mojang fetch returns empty", async () => {
        await renderWith({mojangVersions: []});
        await waitFor(() => {
            expect(screen.getByPlaceholderText("1.21.4")).toBeTruthy();
        });
    });

    it("submit button disabled while loading data", async () => {
        const nodeD = deferred<Awaited<ReturnType<typeof listNodes>>>();
        const netD = deferred<Awaited<ReturnType<typeof listNetworks>>>();
        const fetchD = deferred<{json: () => Promise<{versions: unknown[]}>}>();
        vi.mocked(listNodes).mockReturnValue(nodeD.promise);
        vi.mocked(listNetworks).mockReturnValue(netD.promise);
        const mockFetch = vi.fn().mockReturnValue(fetchD.promise);
        vi.stubGlobal("fetch", mockFetch);

        mockAuth.useAuth.mockReturnValue({user: {permissions: ["server.create"]}});
        render(<NewServerPage />);

        expect(screen.getByText("Create Server")).toBeDisabled();

        nodeD.resolve({data: [node() as unknown as NodeResponse]});
        netD.resolve({data: []});
        fetchD.resolve({json: () => Promise.resolve({versions: []})});

        await waitFor(() => {
            expect(screen.getByText("Create Server")).not.toBeDisabled();
        });
    });

    it("shows version selector for proxy types", async () => {
        await renderWith();
        const user = userEvent.setup();
        const serverTypeSelect = screen.getAllByRole("combobox")[0];
        await selectComboboxOption(user, serverTypeSelect, "VELOCITY");
        expect(screen.getByText("Minecraft Version")).toBeTruthy();
    });

    it("renders network options", async () => {
        await renderWith({networks: [network({id: "n1", name: "Survival"})]});
        const user = userEvent.setup();
        await user.click(screen.getByLabelText("Network"));
        expect(await screen.findByRole("option", {name: "Survival"})).toBeTruthy();
    });

    it("renders back link to /servers", async () => {
        await renderWith();
        expect(screen.getByText("Servers")).toBeTruthy();
    });

    it("in clone mode hides software fields and submits resource overrides", async () => {
        nav.params = new URLSearchParams("clone=srv-1");
        vi.mocked(getServer).mockResolvedValue({
            data: {
                id: "srv-1",
                server_type: "PAPER",
                mc_version: "1.21.5",
                itzg_image_tag: "1.21.5",
                node_id: "node-1",
                network_id: "net-1",
                memory_mb: 4096,
                cpu_limit_millicores: 1024,
                display_name: "Survival World",
                description: "Main survival server",
                custom_server_jar: null,
                container_listen_port: 25565,
                container_protocol: "TCP",
                disable_healthcheck: false,
                force_redownload: false,
            } as unknown as ServerResponse,
            error: undefined,
        });
        vi.mocked(cloneServer).mockResolvedValue({
            data: {id: "new-srv"} as ServerResponse,
            error: undefined,
        });

        await renderWith({nodes: [node({id: "node-1"})], networks: [network({id: "net-1"})]});

        // Software is copied from the source and must not be rendered in clone mode.
        expect(screen.queryByText("Software")).toBeNull();
        expect(document.getElementById("server-type")).toBeNull();
        expect(document.getElementById("itzg-image-tag")).toBeNull();
        // Resources remain editable, prefilled from the source.
        expect(screen.getByDisplayValue("4096")).toBeTruthy();

        const user = userEvent.setup();
        await user.type(screen.getByPlaceholderText("survival-1"), "survival-copy");
        await user.click(screen.getByRole("button", {name: "Clone Server"}));

        await waitFor(() => {
            expect(cloneServer).toHaveBeenCalledWith(
                expect.objectContaining({
                    path: {id: "srv-1"},
                    body: expect.objectContaining({
                        name: "survival-copy",
                        memory_mb: 4096,
                        cpu_limit_millicores: 1024,
                        node_id: "node-1",
                    }),
                }),
            );
        });
        // The network is unchanged from the source, so it is left for the backend to inherit.
        expect(vi.mocked(cloneServer).mock.calls[0][0].body?.network_id).toBeUndefined();
        // Whole-disk copy is the default selection for a clone.
        expect(vi.mocked(cloneServer).mock.calls[0][0].body?.data_copy).toEqual({
            mode: "all",
            include: [],
            exclude: [],
        });
    });

    it("submits a custom data_copy selection in clone mode", async () => {
        nav.params = new URLSearchParams("clone=srv-1");
        vi.mocked(getServer).mockResolvedValue({
            data: {
                id: "srv-1",
                server_type: "PAPER",
                mc_version: "1.21.5",
                itzg_image_tag: "1.21.5",
                node_id: "node-1",
                memory_mb: 2048,
                cpu_limit_millicores: 0,
                display_name: "Survival World",
                description: null,
                custom_server_jar: null,
                container_listen_port: 25565,
                container_protocol: "TCP",
                disable_healthcheck: false,
                force_redownload: false,
            } as unknown as ServerResponse,
            error: undefined,
        });
        vi.mocked(cloneServer).mockResolvedValue({
            data: {id: "new-srv"} as ServerResponse,
            error: undefined,
        });

        await renderWith({nodes: [node({id: "node-1"})]});

        const user = userEvent.setup();
        await user.type(screen.getByPlaceholderText("survival-1"), "survival-custom");
        await selectComboboxOption(user, document.getElementById("data-mode")!, "Custom selection");
        await user.type(document.getElementById("data-include")!, "world/{enter}plugins/**");
        await user.type(document.getElementById("data-exclude")!, "*.log");
        await user.click(screen.getByRole("button", {name: "Clone Server"}));

        await waitFor(() => {
            expect(vi.mocked(cloneServer).mock.calls[0][0].body?.data_copy).toEqual({
                mode: "custom",
                include: ["world/", "plugins/**"],
                exclude: ["*.log"],
            });
        });
    });

    it("submits Bedrock NetherNet signalling config when enabled", async () => {
        vi.mocked(createServer).mockResolvedValue({
            data: {id: "new-srv"} as ServerResponse,
            error: undefined,
        });
        await renderWith({nodes: [node({id: "n1"})]});
        const user = userEvent.setup();
        await user.type(screen.getByPlaceholderText("survival-1"), "bedrock-srv");
        await user.click(screen.getByLabelText("Enable Bedrock"));
        await user.type(screen.getByPlaceholderText("19132"), "19132");
        await user.click(screen.getByText("Create Server"));

        await waitFor(() => {
            expect(createServer).toHaveBeenCalledWith(
                expect.objectContaining({
                    body: expect.objectContaining({
                        bedrock_enabled: true,
                        bedrock_signalling_port: 19132,
                    }),
                }),
            );
        });
    });
});
