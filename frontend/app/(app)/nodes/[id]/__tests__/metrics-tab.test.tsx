import {render, screen, waitFor} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {beforeEach, describe, expect, it, vi} from "vitest";
import {MetricsTab} from "../metrics-tab";

const {subscribeMock} = vi.hoisted(() => ({subscribeMock: vi.fn(() => vi.fn())}));
const getNodeMetrics = vi.hoisted(() => vi.fn());

vi.mock("@/lib/generated/sdk.gen", () => ({getNodeMetrics}));
vi.mock("@/lib/ws-context", () => ({
    useWs: () => ({subscribe: subscribeMock}),
}));

function response(t: string) {
    return {
        data: {
            timestamps: [t],
            cpu_percent: [50],
            ram_used_mb: [4096],
            ram_total_mb: [8192],
            disk_used_bytes: [1073741824],
            disk_total_bytes: [2147483648],
            net_in_bytes: [1024],
            net_out_bytes: [2048],
        },
    };
}

describe("node MetricsTab adapter", () => {
    beforeEach(() => {
        getNodeMetrics.mockReset();
        subscribeMock.mockClear();
    });

    it("loads node history with from/to and renders node charts", async () => {
        const t = new Date().toISOString();
        getNodeMetrics.mockResolvedValue(response(t));

        render(<MetricsTab nodeId="n1" />);

        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());
        const call = getNodeMetrics.mock.calls[0][0];
        expect(call.path).toEqual({id: "n1"});
        expect(call.query).toEqual({from: expect.any(String), to: expect.any(String)});
        expect(screen.getByText("RAM Usage")).toBeInTheDocument();
        expect(screen.getByText("Disk Usage")).toBeInTheDocument();
        expect(screen.getByText("Network I/O")).toBeInTheDocument();
        expect(screen.queryByText("Block I/O")).not.toBeInTheDocument();
    });

    it("re-fetches node history for the selected range", async () => {
        const t = new Date().toISOString();
        getNodeMetrics.mockResolvedValue(response(t));
        render(<MetricsTab nodeId="n1" />);
        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());

        await userEvent.setup().click(screen.getByRole("button", {name: "6h"}));

        await waitFor(() => expect(getNodeMetrics).toHaveBeenCalledTimes(2));
        const first = getNodeMetrics.mock.calls[0][0].query;
        const second = getNodeMetrics.mock.calls[1][0].query;
        expect(new Date(second.to).getTime() - new Date(second.from).getTime()).toBe(6 * 3600 * 1000);
        expect(second.from).not.toBe(first.from);
    });

    it("subscribes to node.metrics for live samples", async () => {
        const t = new Date().toISOString();
        getNodeMetrics.mockResolvedValue(response(t));
        render(<MetricsTab nodeId="n1" />);

        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());
        expect(subscribeMock).toHaveBeenCalledWith("node.metrics", expect.any(Function));
    });
});
