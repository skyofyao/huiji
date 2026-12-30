import sys

if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--self-test":
        from huiji.selftest import run
        raise SystemExit(run(sys.argv[2]))
    import argparse
    parser = argparse.ArgumentParser(description="会记 · Windows 会议整理工具")
    parser.add_argument("--project", help="打开已有工作项目目录")
    parser.add_argument("--no-auto-query", action="store_true", help="打开时暂停自动查询云端订单")
    args = parser.parse_args()
    from huiji.gui import main
    main(project=args.project, auto_query=not args.no_auto_query)
