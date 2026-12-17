import {Component, type ReactNode} from 'react';

interface Props {
  children: ReactNode;
}

interface State {
  hasError: boolean;
  message: string;
}

export class ErrorBoundary extends Component<Props, State> {
  state: State = {hasError: false, message: ''};

  static getDerivedStateFromError(error: unknown): State {
    return {
      hasError: true,
      message: error instanceof Error ? error.message : 'Unexpected application error.',
    };
  }

  render() {
    if (this.state.hasError) {
      return (
        <div className="min-h-[100dvh] bg-[#0D0D0F] text-white flex items-center justify-center p-6">
          <div className="max-w-[400px] w-full bg-[#16171A] border border-[#26282E] rounded-2xl p-6 text-center">
            <h1 className="text-[18px] font-semibold">Something went wrong</h1>
            <p className="mt-2 text-[13px] text-[#9BA0A8] break-words">
              {this.state.message}
            </p>
            <button
              type="button"
              onClick={() => window.location.reload()}
              className="mt-4 min-h-[42px] px-5 rounded-xl bg-[#00D65B] text-black text-[14px] font-semibold cursor-pointer"
            >
              Reload App
            </button>
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}
